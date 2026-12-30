# Robot Fleet · 双车调度模拟器

简体中文 · [English](README.en.md)

两台车同时执行取送任务，第三张订单为什么还在等？如果一台车装货后断联，恢复时会不会再装一次？在浏览器里提交三张订单，查看每辆车的占用情况和每条命令的回执，就能跟着事件时间线验证这两个问题。

![两车都在执行任务，第三单等待空闲车辆](docs/queue.jpg)

V0 使用 Java 21、Spring Boot 3.5.5 和原生网页。服务只监听本机，任务和车辆状态保存在内存中。重启或重置会清空数据，可提前导出 JSON。当前用定时器模拟移动与装卸，尚未接入真车、路权控制或 ROS 2。

## 从源码运行

从仓库根目录执行。Maven Wrapper 首次运行需要联网下载 Maven 3.9.9 和依赖。无需单独安装 Maven、数据库或前端工具。

### Windows PowerShell

为项目准备独立父目录，在仓库旁的 `.tools/temurin-21` 下解压 JDK 21。先确认 `..\.tools\temurin-21\bin\javac.exe` 存在。两个 Windows 入口共用[环境脚本](scripts/project-env.cmd)，在同级 `.tools` 内保存依赖、Java 用户目录和临时文件，仅对当前命令生效。

```powershell
.\jdk21.cmd backend\mvnw.cmd -f backend/pom.xml verify
.\jdk21.cmd java -jar backend\target\backend-0.1.0.jar
```

### Linux / macOS

确保 `JAVA_HOME` 和 `java` 指向 JDK 21。

```sh
./backend/mvnw -f backend/pom.xml verify
java -jar backend/target/backend-0.1.0.jar
```

启动后打开 [双车调度台](http://127.0.0.1:18270/)，按 Ctrl+C 停止。请勿将演示服务暴露到公网。

## 演示

1. 重置后两车在线，R001 在 P1，电量 40%，R002 在 P2，电量 80%。先提交一单，再在 10 秒内提交两单。点击 T003 查看两车的占用记录。第一台车释放后自动接单。
2. 等三单完成后导出事件。重置，在 R001 下点击「下次装货后断联」，再次提交三单。约 11 秒后 T001 停在已装货状态。等待 R002 完成 T002 并接走 T003。
3. 点击「重连并模拟载荷冲突」观察待核对，再点击「重新核对」。也可直接恢复连接。查看 T001 只有一次装货，卸货回执到达后才完成。导出 JSON 后再重置。
4. 要验证接续原命令，在「前往 B」时手动断联，记下命令号再恢复。要验证离线排除，先断开空闲 R001 再提交。暂停新派单只影响等待中的任务。

## 实现入口

- [Simulation](backend/src/main/java/dev/robotfleet/execution/Simulation.java) 在同一临界区完成调度、绑定和首条指令登记。按创建顺序排队，[Dispatcher](backend/src/main/java/dev/robotfleet/dispatch/Dispatcher.java) 按车号择车。
- [VirtualRobot](backend/src/main/java/dev/robotfleet/adapter/VirtualRobot.java) 独立记录任务、载荷、位置、动作进度和当前命令。每秒推进一次，四步分别为 6、4、8、4 拍，相邻动作隔一拍。站点共享，路线示意不按比例，电量固定。
- [静态页](backend/src/main/resources/static/app.js) 每 600 毫秒轮询 `GET /api/v1/snapshot`。可查询 `/api/v1/robots`、`/api/v1/tasks/T001` 和 `/api/v1/tasks/T001/events`。
- 写入使用 JSON，携带快照的 run、version 和新 UUID requestId。POST /api/v1/tasks 固定创建 A 到 B 的普通单。POST /api/v1/simulation/runs 的 operation 支持 pause、resume、reset，针对 robot 还可用 arm、disarm、offline、online、conflict。版本过期返回 409，刷新核对后再操作。仅供单人本机短时演示，重启或重置清空内存。
- [JUnit 用例](backend/src/test/java/dev/robotfleet/SimulationTest.java) 可用 `.\jdk21.cmd backend\mvnw.cmd -f backend/pom.xml test` 重跑。

## 参考与许可

调度职责划分参考 [openTCS 7.5.0](https://github.com/openTCS/opentcs/tree/v7.5.0)。本项目独立运行，未包含 openTCS 源码。

Robot Fleet 自研代码采用 [Apache License 2.0](LICENSE)（SPDX 标识符 `Apache-2.0`）。

[Maven Wrapper](https://github.com/apache/maven-wrapper) 启动脚本沿用 Apache License 2.0。Windows 版 mvnw.cmd 增加了项目环境初始化。第三方依赖遵循各自的许可证，依赖清单见 [pom.xml](backend/pom.xml)。
