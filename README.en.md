# Robot Fleet · Two-robot dispatch simulator

[简体中文](README.md) · English

What happens when three orders compete for two robots? If a robot disconnects after pickup, will it load the same cargo twice when it reconnects? Submit three orders in your browser and follow the event timeline to see which robot holds each order and when each command completes.

![Both robots are busy and the third order is waiting for a free robot](docs/queue-en.png)

The dashboard opens in Simplified Chinese on your first visit. Select **中文** or **English** in the upper right. Your browser remembers your choice for this site. Switching languages preserves running tasks and the selected order. JSON exports keep the original event messages.

V0 runs on Java 21 and Spring Boot 3.5.5 with a Vue 3 dashboard written in TypeScript. The server listens on localhost and keeps all state in memory. Export events as JSON before resetting or restarting. A timer simulates travel and cargo handling. V0 does not control physical robots, manage right of way or integrate with ROS 2.

Enable [MySQL dispatch](docs/mysql-dispatch.md) or [two Python robots over MQTT](docs/mqtt.md) to open the V1 dashboard at the backend root. It tracks stored orders, robot connectivity, action progress, retries and recoveries. The default profile keeps the V0 in-memory demo separate.

## Run from source

Run these commands from the repository root with JDK 21 and Node.js 24 (including npm). The first build needs an internet connection. Run `npm ci` on first use and after lockfile changes. The Maven Wrapper uses Maven 3.9.9. Packaging runs the TypeScript checks and bundles the dashboard with Vite. Only Java 21 is needed to run the resulting JAR.

### Windows PowerShell

Set `JAVA_HOME` to your JDK 21 installation. Check that `java -version` reports Java 21 and `node --version` reports Node.js 24. The included Maven Wrapper downloads Maven automatically.

```powershell
npm.cmd --prefix frontend ci --ignore-scripts
.\backend\mvnw.cmd -f backend/pom.xml clean verify
java -jar backend\target\backend-0.1.0.jar
```

### Linux / macOS

Make sure both `JAVA_HOME` and `java` point to JDK 21.

```sh
npm --prefix frontend ci --ignore-scripts
./backend/mvnw -f backend/pom.xml clean verify
java -jar backend/target/backend-0.1.0.jar
```

Open the [dashboard](http://127.0.0.1:18270/) and press Ctrl+C in the terminal to stop the server when finished. Keep this single-user demo off the public internet.

### Frontend development

[App.vue](frontend/src/App.vue) combines the robot panel, order queue and event timeline. Leave the backend running and start Vite in another terminal with `npm.cmd --prefix frontend run dev` (Windows) or `npm --prefix frontend run dev` (Linux / macOS). Open the local URL printed by Vite. Requests to `/api` use the same simulation at `127.0.0.1:18270`.

## Try the demo

### 1. Queue a third order

Select **English**, then **Reset**. R001 starts at P1 with 40% battery and R002 at P2 with 80%. Click **Submit order** three times within 10 seconds. Select **T003** in the **Order queue**. The timeline shows why it is waiting. The first robot released after unloading takes T003 automatically.

Try **Pause dispatch** while both robots are busy. Active orders continue, but T003 stays queued until you select **Resume dispatch**. Use **Export events** to save the full snapshot before resetting.

### 2. Recover from a conflicting load report

1. Reset the simulation. Under R001, select **Disconnect after next load**. A check mark means the fault is armed. Submit three orders again.
2. After about 11 seconds, R001 disconnects with cargo on board. Select T001, then **Reconnect with a load conflict** under R001.
3. Look for **Checking T001** on the robot and **Review** on the order. R001 is online again, but its assignment stays in place. Leave it in this state until R002 finishes T002 and takes T003.
4. Select **Recheck**. In the timeline, verify that **Load · Confirmed** appears only once for T001. The order completes after **Unload · Confirmed**.

![R001 is online and loaded, but T001 remains under review after a conflicting report](docs/review-en.png)

The screenshot shows **Loaded** on R001 while the conflict event says `loaded=false`. The simulator changes one report to test reconciliation. The robot still holds the cargo. **Recheck** reads the actual state again.

### 3. Resume a command in progress

During **Go to B**, note the command ID, select **Disconnect**, then **Reconnect**. The robot continues the same command. To test eligibility separately, disconnect an idle robot before submitting an order and check which robot receives it.

## Dashboard field guide

The UI calls a pickup and delivery request an *order*. The API calls it a *task*. The paths below refer to `GET /api/v1/snapshot` and the JSON saved by **Export events**.

| Dashboard label | Snapshot field | How to read it |
| --- | --- | --- |
| Online | `robots[].online` | Connected robots divided by total robots. An online robot may still be busy or under review. |
| Queued / Running / Review / Completed | `tasks[].state` | Counts of `QUEUED`, `RUNNING`, `RECONCILING` and `SUCCEEDED`, respectively. |
| Pause dispatch / Resume dispatch | `paused` | When true, the button reads **Resume dispatch**. |
| Battery | `robots[].battery` | Percentage, fixed during V0 simulations. |
| A · Stopped | `robots[].report.position`, `robots[].motion` | Last reported station and movement or action. The map interpolates travel between stations. |
| Loaded / Empty | `robots[].report.loaded` | Whether the robot carries cargo. The square on the map marker means loaded. |
| Idle / Assigned / Checking | `robots[].occupancy`, `robots[].task` | Assignment status and order ID. The raw status values are `空闲`, `已占用` and `核对中`. |
| Disconnect after next load | `robots[].cutAfterLoad` | Select again to cancel the scheduled disconnect. |
| T003 · Unassigned | `tasks[].id`, `tasks[].robot`, `tasks[].reason` | A null robot ID means no assignment. The reason explains a wait or a conflict. |
| Go to A / Load / Go to B / Unload | `tasks[].completed`, `tasks[].current.action` | Number of confirmed steps and active action (`A1`–`A4`). The current command can be null between steps. |
| Run | `run` | The first eight characters identify the simulation on screen. The export contains the full UUID. |

### Read an event

Select an order to filter the **Event timeline**. **All events** restores the full list. The newest event appears first. Exporting always includes all orders and events, even when the timeline is filtered.

In the second screenshot, the row **T001 · R001 · D001 / A2 / C003 · Load · Confirmed** links an order to a specific command.

| Example | Field in `events[]` | Meaning |
| --- | --- | --- |
| T001, R001 | `task`, `robot` | Order and robot IDs |
| D001 | `assignment` | Binding between that order and robot |
| A2 | `action` | Load at station A |
| C003 | `command` | Command ID, also shown as `tasks[].current.id` while active |
| Load · Confirmed | `type`, `message` | An `ACK` event. The exported message is `装货 · 成功确认`. |

### Language settings

The dashboard uses the [Vue I18n Composition API](frontend/src/i18n.ts). Components call `useI18n()` to get `t()` for messages and `d()` for time formatting. Simplified Chinese is the default and fallback language. The browser honors the existing `robotFleet.language` preference (`zh-CN` or `en`). If a translation is missing, only that message falls back to Chinese.

Define new keys in [Simplified Chinese](frontend/src/locales/zh-CN.json) and test the feature in Chinese first. Once the module and its wording are stable, add [English](frontend/src/locales/en.json) and other translations in batches. Keep the same keys and placeholders across translations. For example, `event.ack` uses `{action}` for the translated action name. The [display adapter](frontend/src/fleetText.ts) maps V0 robot states, waiting reasons and events to messages. The API and exported JSON retain their original values.

## Code and API

[Backend packages and entry points](docs/backend-packages.md) (Chinese) covers both the in-memory and persistent modes.

- [Simulation](backend/src/main/java/dev/robotfleet/simulation/Simulation.java) queues orders by creation time. Robot selection, assignment and registration of the first command share one critical section. [Dispatcher](backend/src/main/java/dev/robotfleet/dispatch/Dispatcher.java) selects eligible robots by ID.
- [VirtualRobot](backend/src/main/java/dev/robotfleet/adapter/virtual/VirtualRobot.java) tracks the order, load, position, action progress and current command independently. Each tick lasts one second. Travel to A, loading, travel to B and unloading take 6, 4, 8 and 4 ticks respectively, with one tick between actions. Stations are shared, battery levels stay fixed and the diagram is schematic.
- The [dashboard client](frontend/src/useFleet.ts) polls `GET /api/v1/snapshot` every 600 ms. Inspect `/api/v1/robots`, `/api/v1/tasks/T001` and `/api/v1/tasks/T001/events` for details.
- For JSON writes, include the current snapshot's `run` and `version` and a fresh UUID as `requestId`. Use `POST /api/v1/tasks` for a standard A-to-B order. For `POST /api/v1/simulation/runs`, set `operation` to `pause`, `resume` or `reset`. With a target `robot`, you can also use `arm`, `disarm`, `offline`, `online` or `conflict`. A stale version returns HTTP 409. Refresh and review the state before retrying.
- In the public checkout, `verify` checks the build and packaging. Automated test sources are maintained locally.

## Reference and license

[openTCS 7.5.0](https://github.com/openTCS/opentcs/tree/v7.5.0) inspired the separation of dispatch responsibilities. Robot Fleet runs independently and includes no openTCS source code.

Robot Fleet's original code is distributed under the [Apache License 2.0](LICENSE) (SPDX identifier `Apache-2.0`).

The [Maven Wrapper](https://github.com/apache/maven-wrapper) scripts retain their Apache License 2.0 terms. Dependencies listed in [pom.xml](backend/pom.xml) and [package.json](frontend/package.json) retain their respective licenses.
