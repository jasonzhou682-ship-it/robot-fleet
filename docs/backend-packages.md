# 后端包结构与业务入口

从 [Java 根目录](../backend/src/main/java/dev/robotfleet/) 开始。根包 `dev.robotfleet` 只保留启动类。先按业务找模块，再按职责定位代码。模块内的 `web` 处理 HTTP 或 WebSocket，`application` 编排用例和事务，`persistence` 放 MyBatis Mapper，`model` 放跨职责使用的数据结构。领域类可以直接放在业务包中。

| 业务 | 源码 | 职责 |
|---|---|---|
| 启动 | [Application](../backend/src/main/java/dev/robotfleet/Application.java) | 扫描根包，根据运行配置启用组件。 |
| 模拟场景 | [SimulationApi](../backend/src/main/java/dev/robotfleet/simulation/web/SimulationApi.java)、[Simulation](../backend/src/main/java/dev/robotfleet/simulation/Simulation.java) | 接收 V0 请求，推进逻辑时钟，维护内存队列并处理故障注入。 |
| 任务与车辆 | [Order](../backend/src/main/java/dev/robotfleet/task/Order.java)、[Robot](../backend/src/main/java/dev/robotfleet/fleet/Robot.java) | Order 约束动作顺序、确认和恢复。Robot 表示内存场景的车辆及其绑定。 |
| 派单 | [DispatchApi](../backend/src/main/java/dev/robotfleet/dispatch/web/DispatchApi.java)、[DispatchService](../backend/src/main/java/dev/robotfleet/dispatch/application/DispatchService.java)、[QueueWorker](../backend/src/main/java/dev/robotfleet/dispatch/application/QueueWorker.java) | 接口接收请求，后台任务扫描队首。服务在事务内完成占用、建命令和处理结果。 |
| 策略与存储 | [Dispatcher](../backend/src/main/java/dev/robotfleet/dispatch/Dispatcher.java)、[Instruction](../backend/src/main/java/dev/robotfleet/dispatch/model/Instruction.java)、[DispatchMapper](../backend/src/main/java/dev/robotfleet/dispatch/persistence/DispatchMapper.java) | Dispatcher 为内存车队选车。数据库候选查询使用相同策略。Instruction 在投递和核对间传递命令标识。 |
| 设备投递 | [RobotSessions](../backend/src/main/java/dev/robotfleet/delivery/application/RobotSessions.java)、[RobotState](../backend/src/main/java/dev/robotfleet/delivery/model/RobotState.java)、[DeliveryMapper](../backend/src/main/java/dev/robotfleet/delivery/persistence/DeliveryMapper.java) | 核对设备状态、会话和进度，领取到期待发消息，记录结果与重试。 |
| 设备适配 | [VirtualRobot](../backend/src/main/java/dev/robotfleet/adapter/virtual/VirtualRobot.java)、[MqttGateway](../backend/src/main/java/dev/robotfleet/adapter/mqtt/MqttGateway.java) | 前者在进程内模拟动作。后者通过 MQTT 发布指令、请求快照、接收结果。 |
| 调度台入口 | [DashboardMode](../backend/src/main/java/dev/robotfleet/dashboard/web/DashboardMode.java)、[DashboardApi](../backend/src/main/java/dev/robotfleet/dashboard/web/DashboardApi.java)、[DashboardSocket](../backend/src/main/java/dev/robotfleet/dashboard/web/DashboardSocket.java) | 返回运行模式，提供 HTTP 快照和 WebSocket 变化通知。 |
| 调度台查询 | [DashboardService](../backend/src/main/java/dev/robotfleet/dashboard/application/DashboardService.java)、[DashboardMapper](../backend/src/main/java/dev/robotfleet/dashboard/persistence/DashboardMapper.java) | 在一致的读事务里组装列表、当前任务、车辆、历史和核对证据。 |
| 人工核对 | [ReviewApi](../backend/src/main/java/dev/robotfleet/review/web/ReviewApi.java)、[ReviewService](../backend/src/main/java/dev/robotfleet/review/application/ReviewService.java)、[ReviewMapper](../backend/src/main/java/dev/robotfleet/review/persistence/ReviewMapper.java) | 接收补发申请，在事务内复核证据、领取原消息、登记审计，提交后再通知网关。 |

## 从一次请求读代码

1. **内存模拟**　`SimulationApi` 把请求交给 `Simulation.apply`。派单时由 `Dispatcher` 筛选车辆，`Order` 维护动作进度，`VirtualRobot` 模拟设备。
2. **持久化派单**　`DispatchApi` 受理建单，`QueueWorker` 另行扫描队首。先看 `DispatchService.dispatch` 怎样锁定任务并写入分配，再看 `start` 怎样登记命令与待发消息。手动确认和 MQTT 回报最终都由 `complete` 校验和推进。
3. **MQTT 投递**　`MqttGateway.deliver` 查询到期消息，调用 `RobotSessions.claim` 领取后发送。设备快照走 `verify`，动作结果走 `DispatchService.receive`。只收到状态快照不会完成动作。
4. **查看进度**　`DashboardSocket` 推送变化游标。[前端](../frontend/src/useDispatch.ts) 再请求 `DashboardApi`。由 `DashboardService.snapshot` 在同一读事务内生成页面数据。
5. **人工补发**　`ReviewApi` 把请求交给 `ReviewService.retry`。领取和审计提交后，`MqttGateway.onManualRetry` 才发送原命令。重试不创建新分配。

## 运行模式

| Spring 配置 | 调度与执行 | 操作说明 |
|---|---|---|
| 默认 | V0，内存模拟、进程内回执 | [双车演示](../README.md) |
| `mysql` | V1，数据库自动派单、手动模拟确认 | [MySQL 调度](mysql-dispatch.md) |
| `mysql,mqtt` | V1，数据库自动派单、设备返回结果 | [双车 MQTT](mqtt.md) |

包调整保留原有 HTTP 路径、JSON 字段、WebSocket 地址、MQTT 主题和[数据库迁移](../backend/src/main/resources/db/migration/)。历史文档中的 `Api` 对应 `SimulationApi`，原 `execution.Simulation` 迁入 `simulation`。原根包下的 `persistence` 已按业务拆分。
