# V1 MySQL 持久化与原子派单

启用 `mysql` 配置后，后端首页自动加载 V1 调度台，使用 `/api/v1/dispatch` 接口。已有的 `/api/v1/snapshot`、重置和定时推进只作用于 V0 内存场景。

## 使用调度台

打开 [V1 首页](http://127.0.0.1:18271/)，筛选或翻页查找任务，每页 8 单。点击车辆卡片中的任务号可直接查看在途单。仅启用 mysql 时，页面标明手动模拟，点击确认按钮依次模拟四步成功。启用 mysql,mqtt 后由设备确认，页面不提供手动确认按钮。

`GET /api/v1/dispatch/dashboard` 用同一读事务返回车队、统计、任务列表、选中任务和历史。查询参数为 filter、page 和 task。WebSocket `/ws/events` 推送变化游标，页面重读快照，断开时降级轮询。读取失败时保留最后一次快照、标明过期并暂停写入。独立运行 Vite 时可在启动进程设置 `FLEET_API=http://127.0.0.1:18271`，默认代理到 18270。

动作进度以数据库成功确认数为准。重试计数为每条命令的领取次数减去首发，最低为零。领取后即使网络发送失败也计数。异常记录从 V3 数据库迁移启用后开始写入，不补造旧记录。心跳超过 3 秒未更新显示离线，刚启动尚未收到本轮快照显示未连接。

## 准备

使用专用 MySQL 8.0 空库及仅可管理该库的账号。应用启动时 Flyway 执行[迁移](../backend/src/main/resources/db/migration/V1__dispatch.sql)，写入两辆模拟车 R001、R002。仅用于本机模拟。请勿使用共享业务库。

在启动进程中提供以下环境变量，密码通过本地密钥管理工具注入，不写入仓库。

| 变量 | 含义 |
| --- | --- |
| FLEET_DB_URL | 例如 `jdbc:mysql://127.0.0.1:33387/fleet_dev?sslMode=REQUIRED&connectionTimeZone=UTC` |
| FLEET_DB_USER | 专用数据库账号 |
| FLEET_DB_PASSWORD | 专用账号密码 |

按 [README](../README.md) 构建，启动时加上 `--spring.profiles.active=mysql --server.port=18271`。未启用时无需数据库。持久化部分使用 MyBatis Spring Boot Starter 3.0.5、Flyway 11.7.2 和 MySQL Connector/J 9.4.0。

## 排队和自动派单

启用 mysql 后，每 250 毫秒按创建时间、任务号取队首，选择编号最小的可用车辆。两车忙时保留 QUEUED，释放后自动重试。保留手动派单接口，已分配时返回 409。需要单独验证手动竞争时设置 `--fleet.auto=false`。

下面的手动确认仅适用于 mysql 模式。使用两台 [Python 模拟机器人](mqtt.md) 时，启用 mysql,mqtt，等待设备回报。切换模式前请先完成所有在途任务，已有命令保留原投递方式。

以下 PowerShell 示例固定从 A 取货、送到 B。每次新建任务使用新的 UUID，重试同一次请求保留原 UUID。

```powershell
$api = 'http://127.0.0.1:18271/api/v1/dispatch'
$key = [guid]::NewGuid().ToString()
$view = Invoke-RestMethod -Method Post -Uri "$api/tasks" -Headers @{'Idempotency-Key'=$key}
$id = $view.task.taskId
Start-Sleep -Milliseconds 500
$view = Invoke-RestMethod -Uri "$api/tasks/$id"
$view.current
```

如果 current 为空，请先查询车辆占用并等待分配，再重新读取任务详情。

仅在模拟场景中使用以下成功确认。每次将 current 原样回传，四次依次表示到达 A、装货、到达 B、卸货。

```powershell
foreach ($step in 'A1','A2','A3','A4') {
    if ($view.current.actionId -ne $step) { throw '请先核对当前任务状态' }
    $body = $view.current | ConvertTo-Json -Compress
    $view = Invoke-RestMethod -Method Post -Uri "$api/simulation/confirm" -Body $body -ContentType application/json
    $view.task
}
Invoke-RestMethod -Uri "$api/tasks/$id"
Invoke-RestMethod -Uri "$api/tasks"
```

详情包含任务、有效绑定、当前命令与事件。列表返回最近 100 张任务。重启后可按任务号重新读取。数据库记录代表已提交的进度，无法据此断定设备实际完成了动作。

## 事务与验收

[派单服务](../backend/src/main/java/dev/robotfleet/dispatch/application/DispatchService.java) 先锁任务再选取并锁定空闲、在线、空载的车辆。任务号和车辆号在有效分配表各有唯一约束。条件更新校验版本和受影响行数，任一步失败回滚。命令和 outbox 一起写入，PENDING 表示等待确认。只有 MQTT 模式创建的命令由投递器发送。

模拟回报核对当前命令、任务、车辆、分配和动作。重复或过期命令不推进。装货后保留载荷，到达 B 仍保留占用，确认卸货才删除活动绑定。历史命令和事件保留。

手动验收时，在独立模拟库连续创建三单。确认前两单占用不同车辆，第三单等待。逐步确认第一单，到达 B 时仍保留占用，卸货确认后再检查第三单获配。
