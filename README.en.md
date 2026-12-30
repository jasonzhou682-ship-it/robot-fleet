# Robot Fleet · Two-robot dispatch simulator

[简体中文](README.md) · English

What happens when three orders compete for two robots? If a robot disconnects after pickup, will it load the same cargo twice when it reconnects? Submit three orders in your browser and follow the event timeline to see which robot holds each order and when each command completes.

![Both robots are busy and the third order is waiting for a free robot](docs/queue.jpg)

V0 runs on Java 21 and Spring Boot 3.5.5 with a plain HTML, CSS and JavaScript dashboard. The dashboard is in Chinese. The server listens on localhost and keeps all state in memory. Export events as JSON before resetting or restarting. A timer simulates travel and cargo handling. V0 does not control physical robots, manage right of way or integrate with ROS 2.

## Run from source

Run the commands from the repository root. The Maven Wrapper downloads Maven 3.9.9 and dependencies on the first run. You only need a JDK and an internet connection. No separate Maven installation, database or frontend build is required.

### Windows PowerShell

Use a dedicated parent directory. Place the repository and a `.tools` directory side by side. Extract JDK 21 into `.tools/temurin-21` and check that `..\.tools\temurin-21\bin\javac.exe` exists. Both Windows launchers use the same [environment script](scripts/project-env.cmd) to keep dependencies, the Java user home and temporary files under `.tools`. The settings apply only to the command you run.

```powershell
.\jdk21.cmd backend\mvnw.cmd -f backend/pom.xml verify
.\jdk21.cmd java -jar backend\target\backend-0.1.0.jar
```

### Linux / macOS

Make sure both `JAVA_HOME` and `java` point to JDK 21.

```sh
./backend/mvnw -f backend/pom.xml verify
java -jar backend/target/backend-0.1.0.jar
```

Open the [dashboard](http://127.0.0.1:18270/) and press Ctrl+C in the terminal to stop the server when finished. Keep this single-user demo off the public internet.

## Try the demo

1. **Queue a third order.** Select **重置场景** (reset). R001 starts at P1 with 40% battery and R002 at P2 with 80%. Both are online. Click **提交任务** (submit) once, then twice more within 10 seconds. Select T003 to see which orders occupy both robots. The first robot to become available takes T003 automatically.
2. **Disconnect after pickup.** Once all orders finish, click **导出事件** (export events). Reset, select **下次装货后断联** under R001 and submit three orders again. After about 11 seconds, T001 pauses with cargo on board. R002 finishes T002 and takes T003.
3. **Reconcile conflicting reports.** Select **重连并模拟载荷冲突** to reconnect with a conflicting load report. Check that T001 awaits reconciliation, then click **重新核对** to recheck. You can also reconnect normally. Verify that T001 loads only once and completes only after the unload acknowledgement. Export the JSON before resetting.
4. **Check recovery and eligibility.** Disconnect a robot during **前往 B** (travel to B). Note the command ID and verify that it stays the same after reconnection. To check eligibility, disconnect idle R001 before submitting an order. **暂停新派单** pauses assignment of waiting orders while active orders continue.

## Code and API

- [Simulation](backend/src/main/java/dev/robotfleet/execution/Simulation.java) queues orders by creation time. Robot selection, assignment and registration of the first command share one critical section. [Dispatcher](backend/src/main/java/dev/robotfleet/dispatch/Dispatcher.java) selects eligible robots by ID.
- [VirtualRobot](backend/src/main/java/dev/robotfleet/adapter/VirtualRobot.java) tracks the order, load, position, action progress and current command independently. Each tick lasts one second. Travel to A, loading, travel to B and unloading take 6, 4, 8 and 4 ticks respectively, with one tick between actions. Stations are shared, battery levels stay fixed and the diagram is schematic.
- The [dashboard](backend/src/main/resources/static/app.js) polls `GET /api/v1/snapshot` every 600 ms. Inspect `/api/v1/robots`, `/api/v1/tasks/T001` and `/api/v1/tasks/T001/events` for details.
- For JSON writes, include the current snapshot's `run` and `version` and a fresh UUID as `requestId`. Use `POST /api/v1/tasks` for a standard A-to-B order. For `POST /api/v1/simulation/runs`, set `operation` to `pause`, `resume` or `reset`. With a target `robot`, you can also use `arm`, `disarm`, `offline`, `online` or `conflict`. A stale version returns HTTP 409. Refresh and review the state before retrying.
- Run the [JUnit tests](backend/src/test/java/dev/robotfleet/SimulationTest.java) by replacing `verify` with `test` in the build command above.

## Reference and license

[openTCS 7.5.0](https://github.com/openTCS/opentcs/tree/v7.5.0) inspired the separation of dispatch responsibilities. Robot Fleet runs independently and includes no openTCS source code.

Robot Fleet's original code is distributed under the [Apache License 2.0](LICENSE) (SPDX identifier `Apache-2.0`).

The [Maven Wrapper](https://github.com/apache/maven-wrapper) scripts retain their Apache License 2.0 terms. The Windows launcher `mvnw.cmd` also initializes the project environment. Dependencies listed in [pom.xml](backend/pom.xml) retain their respective licenses.
