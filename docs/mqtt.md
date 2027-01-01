# V1 双车 MQTT 实验

本地单实例，固定 R001 和 R002 两台逻辑客户端。设备用 SQLite 提交一次模拟动作及其结果。测试范围不含真机、物理仿真、安全联锁和公网部署。

## 环境和启动顺序

1. 准备 [MySQL 专用库、数据库环境变量和后端 JAR](mysql-dispatch.md)。确认没有尚未完成的手动确认任务。
2. 用 Python 3.12 独立虚拟环境安装 [requirements.txt](../simulator/requirements.txt)。代理使用 aMQTT 0.11.3，模拟车使用 Paho 2.1.0，Java 使用 Paho 1.2.5。所有进程使用本机回环地址，端口默认 18883。选用其他端口时，Python 设置 FLEET_MQTT_PORT，后端指定 --fleet.mqtt.port。
3. 在启动环境生成三个独立的随机口令。仅向相应进程提供下表中的变量。代理校验用户名和客户端编号一致，拒绝遗嘱和未授权的主题。协议为本机明文 TCP，禁止暴露到外网。
4. 在仓库根目录分别启动以下进程。把 DATA 替换为仓库外的专用模拟数据目录。每次重启沿用原目录，不要清空在途动作证据。

| 进程 | 身份变量 | 启动命令 |
| --- | --- | --- |
| 代理 | FLEET_KEY_dispatch、FLEET_KEY_R001、FLEET_KEY_R002 | `python simulator/broker.py` |
| R001 | FLEET_KEY_R001 | `python simulator/robot.py R001 --data DATA` |
| R002 | FLEET_KEY_R002 | `python simulator/robot.py R002 --data DATA` |
| 后端 | FLEET_MQTT_PASSWORD 与代理的 FLEET_KEY_dispatch 相同，另加数据库变量 | `java -jar backend/target/backend-0.1.0.jar --spring.profiles.active=mysql,mqtt --server.port=18271` |

## 对照选车策略

在后端启动命令末尾加 `--fleet.strategy=BATTERY` 可启用高电量优先。默认值 `ID` 按车号升序。两种策略都先排除不可用车辆，电量相同按车号升序。V5 迁移给 R001 和 R002 分别设置固定模拟电量 40% 和 80%。设备不回传电量，执行任务也不扣电。

等两车都在线、已核对且空闲，再连续提交三单。默认首单应选 R001，高电量优先应选 R002。切换前先等三单结束，再重启后端并等待双车重新核对。调度台显示当前策略。查历史分配时以 `task_event` 中对应 `ASSIGN` 行的 `strategy` 为准，迁移前的记录允许为空。

仅在独立模拟场景中，给高电量模式的 R002 启动命令加 `--load-outage 6 --conflict-snapshots 4`。首次装货结果写入 SQLite 后车辆断联 6 秒，重连后前四次快照反转载荷。首单应保留绑定，R001 完成第二单后接第三单。查看首单的离线、冲突与恢复记录，按 A2 命令号核对模拟车日志中只有一次 `EXECUTE`。再次演示前重启 R002 以重新启用单次故障。

## 三单验收

打开[调度工作台](http://127.0.0.1:18271/)，两车在线后点击三次“新建取送单”。选择任务查看四步进度和重试次数，切到“异常与恢复”可查看最近 50 条全车队记录，点击任务号返回该单时间线。下面的 PowerShell 示例也可以独立提交三单。

```powershell
$api = 'http://127.0.0.1:18271/api/v1/dispatch'
Invoke-RestMethod "$api/robots" | Format-Table
$ids = foreach ($i in 1..3) {
    $v = Invoke-RestMethod -Method Post -Uri "$api/tasks" -Headers @{'Idempotency-Key'=[guid]::NewGuid().ToString()}
    $v.task.taskId
}
Start-Sleep -Seconds 5
foreach ($id in $ids) {
    $view = Invoke-RestMethod "$api/tasks/$id"
    $view.task
    $view.events | Format-Table
}
```

预期前两单分别占用两车，第三单等待任一车辆卸货后自动获配。三单各有 4 条 ACK 和 1 条 DONE。停止顺序为后端、两车、代理、数据库。

## 可靠投递的边界

- 主题为 `fleet/local/demo/{robotId}/{control|state|command|result}`，QoS 1，不保留。每秒请求一次完整快照。会话、随机请求号、递增序号和最近动作共同用于核对。超过 3 秒无有效快照、重启或状态冲突时暂停派发，保留绑定。
- 命令与待发记录同事务创建。投递器每 200 毫秒查询到期记录，用条件更新领取，提交后才发布。PUBACK 不能确认装卸。首发后最多重发 3 次，每轮至少间隔 3 秒且需要更新的核对快照。命令号、消息号保持不变，会话和有效期按次更新。
- 设备根据命令号查找持久化结果，同号不同内容拒绝。平台验证车号、会话、任务、分配、动作、命令、位置和载荷，事务内登记 inbox、结束原 outbox、推进任务并生成下一动作。乱序和过期回报不推进。
- 4 次领取后仅查询原结果。若命令从未到达且设备查不到结果，保留占用等待人工核对。此时检查 robots 的 attempts、verified 和设备日志。没有自动解除或强制重派接口。
- 仅在独立测试库使用 `--drop-results 3` 模拟结果落盘后丢失三次回执。设备日志应显示相同事件号的 3 条 DROP 和对应命令的 1 条 EXECUTE。模拟器使用本机时钟，不模拟移动耗时。

## 自动重试耗尽后如何核对

仅适用于本地 MQTT 模拟。首发和三次自动重试都已领取后，在任务详情查看“人工核对”。平台继续查询结果。如果设备已有结果，仍通过原收件箱去重并推进。没有设备回报时保持原分配。

1. 对照任务号、机器人、原命令号、动作、位置、载荷和最近心跳。等待最后一次命令过期，并收到新快照。旧版模拟车未返回查询证据时，不允许补发。
2. 设备明确返回没有该命令的结果，且进度、载荷和会话均通过核对时，填写模拟操作人和核对依据。确认无误后勾选并点击“补发原命令”。操作人由本地用户填写，未接入账号认证。
3. 查看任务时间线和“异常与恢复”。“人工补发已登记”只说明已领取一次额外投递。只有设备成功回报才能推进动作。若此次仍无结果，等待新证据后重新核对。不得清空设备记录、强制释放或新建替代任务。

`POST /api/v1/dispatch/tasks/{id}/retry` 接收 commandId、sessionId、attempts、operator、reason。服务端按任务、车辆顺序锁定，重新校验当前证据和领取次数。相同请求重复提交、会话失效或指令已变化返回 409，参数缺失返回 400。登记成功返回 202。领取和审计同事务提交，随后沿用原消息号和命令号发送，不重置三次自动重试额度。

在独立模拟环境给 R001 加 `--drop-commands 4` 可复现四次命令在执行前丢失。与 `--drop-results 3` 的区别是后者已写入设备结果，重发只会返回原结果。模拟器的 SQLite 记录与模拟动作一起提交，真机不能仅凭本地无记录判定动作未执行。

## 复查任务结果

按上面的三单示例获取任务号，逐单查看事件。模拟丢回执时，用同一命令号对照任务时间线和设备日志，确认重试没有重复执行。自动化测试源码仅在本地维护。
