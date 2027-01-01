# Robot Fleet · 双车调度模拟器

简体中文 · [English](README.en.md)

两台车同时执行取送任务，第三张订单为什么还在等？如果一台车装货后断联，恢复时会不会再装一次？在浏览器里提交三张订单，查看每辆车的占用情况和每条命令的回执，就能跟着事件时间线验证这两个问题。

![两车都在执行任务，第三单等待空闲车辆](docs/queue.jpg)

首次打开默认显示简体中文。点击右上角的 **English** 可切换到英文，点击 **中文** 可切回中文。浏览器会沿用上次的选择。切换时正在执行的任务和选中的订单保持不变。导出的 JSON 保留原始事件文本。

V0 使用 Java 21、Spring Boot 3.5.5 和 Vue 3 + TypeScript 调度台。服务只监听本机，任务和车辆状态保存在内存中。重启或重置会清空数据，可提前导出 JSON。当前用定时器模拟移动与装卸，尚未接入真车、路权控制或 ROS 2。

启用 [MySQL 自动派单](docs/mysql-dispatch.md)或 [MQTT 双车模拟](docs/mqtt.md)后，打开后端首页即可使用 V1 调度台。页面显示持久化任务、设备状态、动作进度、重试次数与恢复记录。未启用 MySQL 时仍提供 V0 内存演示，重置演示不影响数据库。

## 从源码运行

从仓库根目录执行。准备 JDK 21 和 Node.js 24（含 npm），首次构建需要联网。首次使用或锁文件更新后执行 `npm ci`。Maven Wrapper 使用 Maven 3.9.9，打包时自动检查 TypeScript 类型并用 Vite 构建页面。启动生成的 JAR 只需要 Java 21。

### Windows PowerShell

将 `JAVA_HOME` 指向已安装的 JDK 21，确认 `java -version` 显示 Java 21，`node --version` 显示 Node.js 24。仓库自带的 Maven Wrapper 会自动下载 Maven。

```powershell
npm.cmd --prefix frontend ci --ignore-scripts
.\backend\mvnw.cmd -f backend/pom.xml clean verify
java -jar backend\target\backend-0.1.0.jar
```

### Linux / macOS

确保 `JAVA_HOME` 和 `java` 指向 JDK 21。

```sh
npm --prefix frontend ci --ignore-scripts
./backend/mvnw -f backend/pom.xml clean verify
java -jar backend/target/backend-0.1.0.jar
```

启动后打开 [双车调度台](http://127.0.0.1:18270/)，按 Ctrl+C 停止。请勿将演示服务暴露到公网。

### 前端开发

[Vue 入口组件](frontend/src/App.vue) 组合车辆、任务队列和事件时间线。调试页面时保持后端运行，在另一个终端执行 `npm.cmd --prefix frontend run dev`（Windows）或 `npm --prefix frontend run dev`（Linux / macOS），打开 Vite 输出的本地地址。开发服务器将 `/api` 转发到 `127.0.0.1:18270`，与原页面共用同一模拟场景。

## 演示

1. 重置后两车在线，R001 在 P1，电量 40%，R002 在 P2，电量 80%。先提交一单，再在 10 秒内提交两单。点击 T003 查看两车的占用记录。第一台车释放后自动接单。
2. 等三单完成后导出事件。重置，在 R001 下点击「下次装货后断联」，再次提交三单。约 11 秒后 T001 停在已装货状态。等待 R002 完成 T002 并接走 T003。
3. 点击「重连并模拟载荷冲突」观察待核对，再点击「重新核对」。也可直接恢复连接。查看 T001 只有一次装货，卸货回执到达后才完成。导出 JSON 后再重置。
4. 要验证接续原命令，在「前往 B」时手动断联，记下命令号再恢复。要验证离线排除，先断开空闲 R001 再提交。暂停新派单只影响等待中的任务。

## 界面字段与语言设置

选择一张任务卡片可以筛选事件时间线。「全部事件」恢复完整列表。「导出事件」始终保存完整快照，字段与 `GET /api/v1/snapshot` 一致。

| 中文 / English | 快照字段 | 含义 |
| --- | --- | --- |
| 在线 / Online | `robots[].online` | 在线车辆数与车辆总数。在线车辆也可能正在核对。 |
| 等待 / 执行中 / 待核对 / 已完成 | `tasks[].state` | 对应 Queued、Running、Review、Completed，原始值依次为 `QUEUED`、`RUNNING`、`RECONCILING`、`SUCCEEDED`。 |
| 暂停新派单 / Pause dispatch | `paused` | 暂停后，正在执行的任务继续运行，按钮变为「恢复新派单」。 |
| 电量 / Battery | `robots[].battery` | 百分比，模拟期间固定。 |
| 车辆与路线 / Robots and routes | `robots[].report.position`、`robots[].motion` | 最后上报的站点和动作，地图按进度显示移动。 |
| 载货 / Loaded | `robots[].report.loaded` | 车辆是否载货。车标上的方块表示有货。 |
| 空闲 / 已占用 / 核对中 | `robots[].occupancy`、`robots[].task` | 对应 Idle、Assigned、Checking，后面显示绑定的任务号。 |
| 下次装货后断联 / Disconnect after next load | `robots[].cutAfterLoad` | 勾选后生效，再点一次取消。 |
| 未分车 / Unassigned | `tasks[].robot`、`tasks[].reason` | 未分配时车辆编号为空，原因栏说明等待或核对原因。 |
| 前往 A / 装货 / 前往 B / 卸货 | `tasks[].completed`、`tasks[].current.action` | 已确认的步数与当前动作号（`A1` 至 `A4`）。两个动作之间 `current` 可能为空。 |
| 运行编号 / Run | `run` | 页面显示前八位，导出文件保留完整 UUID。 |

例如，时间线中的 `D001 / A2 / C003` 分别对应 `events[].assignment`（分配号）、`action`（装货动作）和 `command`（命令号）。切到英文后，「装货 · 成功确认」显示为 **Load · Confirmed**，导出事件仍保留原始 `message` 和 `ACK` 类型。

### 维护翻译

调度台通过 [Vue I18n 配置](frontend/src/i18n.ts) 使用 Composition API。组件用 `useI18n()` 获取 `t()` 和 `d()`，分别翻译文案和格式化时间。简体中文是默认和回退语言。浏览器通过 `robotFleet.language` 保存 `zh-CN` 或 `en`。已有的英文偏好继续生效，缺少译文时仅对应文案显示中文。

新增功能先在[中文语言包](frontend/src/locales/zh-CN.json)定义语义键并完成中文界面测试。模块功能和中文文案稳定后，按模块分批补齐[英文](frontend/src/locales/en.json)及其他语言。补译时保持键名和占位符一致。例如 `event.ack` 用 `{action}` 插入当前语言的动作名。[字段转换模块](frontend/src/fleetText.ts) 负责把 V0 后端的车辆状态、等待原因和事件转换成界面文案。

## 实现入口

[后端包结构与业务入口](docs/backend-packages.md) 按业务模块列出 V0、V1 的接口、应用服务和数据访问类。

- [Simulation](backend/src/main/java/dev/robotfleet/simulation/Simulation.java) 在同一临界区完成调度、绑定和首条指令登记。按创建顺序排队，[Dispatcher](backend/src/main/java/dev/robotfleet/dispatch/Dispatcher.java) 按车号择车。
- [VirtualRobot](backend/src/main/java/dev/robotfleet/adapter/virtual/VirtualRobot.java) 独立记录任务、载荷、位置、动作进度和当前命令。每秒推进一次，四步分别为 6、4、8、4 拍，相邻动作隔一拍。站点共享，路线示意不按比例，电量固定。
- [快照轮询模块](frontend/src/useFleet.ts) 每 600 毫秒轮询 `GET /api/v1/snapshot`。可查询 `/api/v1/robots`、`/api/v1/tasks/T001` 和 `/api/v1/tasks/T001/events`。
- 写入使用 JSON，携带快照的 run、version 和新 UUID requestId。POST /api/v1/tasks 固定创建 A 到 B 的普通单。POST /api/v1/simulation/runs 的 operation 支持 pause、resume、reset，针对 robot 还可用 arm、disarm、offline、online、conflict。版本过期返回 409，刷新核对后再操作。仅供单人本机短时演示，重启或重置清空内存。
- 公开仓库的 `verify` 用于检查构建和打包。自动化测试源码仅在本地维护。

## 参考与许可

调度职责划分参考 [openTCS 7.5.0](https://github.com/openTCS/opentcs/tree/v7.5.0)。本项目独立运行，未包含 openTCS 源码。

Robot Fleet 自研代码采用 [Apache License 2.0](LICENSE)（SPDX 标识符 `Apache-2.0`）。

[Maven Wrapper](https://github.com/apache/maven-wrapper) 启动脚本沿用 Apache License 2.0。第三方依赖遵循各自的许可证，依赖清单见 [pom.xml](backend/pom.xml) 和 [package.json](frontend/package.json)。
