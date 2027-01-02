package dev.robotfleet.simulation;

import dev.robotfleet.adapter.virtual.VirtualRobot.Report;
import dev.robotfleet.dispatch.Dispatcher;
import dev.robotfleet.fleet.Robot;
import dev.robotfleet.task.Order;
import dev.robotfleet.task.Order.Action;
import dev.robotfleet.task.Order.Command;
import dev.robotfleet.task.Order.State;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static dev.robotfleet.task.Order.State.QUEUED;
import static dev.robotfleet.task.Order.State.RECONCILING;
import static dev.robotfleet.task.Order.State.RUNNING;
import static dev.robotfleet.task.Order.State.SUCCEEDED;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;

/**
 * 内存模拟场景的核心编排服务（单例），持有整个 V0 模拟的全部运行状态。
 *
 * <p>只在内存中运行（{@code SimulationApi} 的 {@code /api/v1/snapshot} 等接口读写它）：
 * 无论激活什么 Spring Profile 都会创建，但在启用 {@code mysql} 持久化模式时它只服务 V0 内存演示，
 * 与数据库里的 V1 派单互不影响。
 *
 * <p>它是 HTTP 写入、定时推进和快照读取的唯一入口，承担四件事：
 * <ol>
 *   <li>受理写请求：做参数校验、幂等重放判断和乐观并发（run + version）校验，再执行具体操作；
 *       参见 {@link #apply(Input)}。</li>
 *   <li>派单：把排队的订单按顺序分配给可用车辆，参见 {@link #dispatch()} 和 {@link #start(Robot)}。</li>
 *   <li>定时推进：每秒（{@link #tick()}）让设备侧模拟车走一步，处理动作确认、任务完成和装货后断联。</li>
 *   <li>异常与核对：失联（{@link #disconnect(Robot)}）和恢复后的状态核对（{@link #control(Robot, String)}）。</li>
 * </ol>
 *
 * <p>并发模型：所有状态都放在内存里，没有数据库。{@code apply}、{@code tick}、{@code snapshot}
 * 三个公有方法都加了 {@code synchronized}，以本对象为同一把锁，保证 HTTP 线程、定时器线程和
 * 读请求串行访问 fleet、queue、events；私有的 dispatch、start、reset、control、disconnect、view
 * 都只在持有锁的方法（或构造器）里被调用。
 */
@Service
public class Simulation {
    /**
     * 一条事件日志，用于界面时间线和 {@code /tasks/{id}/events}。
     * 事件只追加；每次业务事件写入都会让快照版本号（事件总数）加一。
     *
     * @param seq        事件序号，从 1 开始连续递增（写入时等于当前事件数 + 1）
     * @param time       事件发生时刻
     * @param task       相关任务号，可为 null
     * @param robot      相关车辆编号，可为 null
     * @param assignment 相关分配号，可为 null
     * @param leg        命令所属行程段（L1/L2），可为 null
     * @param action     命令对应的动作，可为 null
     * @param command    命令号，可为 null
     * @param type       事件类型代码：RESET、CREATE、DISPATCH、WAIT、ASSIGN、START、ACK、DONE、
     *                   OFFLINE、FAULT、ONLINE、CONFLICT、MATCH
     * @param message    面向用户的中文描述
     */
    public record Event(int seq, Instant time, String task, String robot, String assignment,
                        String leg, Action action, String command, String type, String message) {}
    /**
     * 单台车的界面视图，由 {@link Simulation#view(Robot)} 组装。
     *
     * @param id            车辆编号
     * @param battery       电量（仅展示，也供高电量优先策略的选车使用）
     * @param online        调度端认为是否在线
     * @param cutAfterLoad  是否已设置“下次装货后断联”的故障注入
     * @param task          当前绑定的任务号；空闲时为 null
     * @param occupancy     占用状态文案：空闲 / 核对中 / 已占用
     * @param motion        运动状态文案：离线 / 静止 / 当前动作名称
     * @param report        设备侧原始状态报告
     */
    public record Vehicle(String id, int battery, boolean online, boolean cutAfterLoad, String task,
                          String occupancy, String motion, Report report) {}
    /**
     * 单张任务的界面视图。
     *
     * @param id         任务号
     * @param state      当前状态
     * @param robot      绑定的车辆编号，未分配为 null
     * @param assignment 分配号，未分配为 null
     * @param reason     等待或异常原因，空串表示无
     * @param completed  已确认完成的动作数（0~4）
     * @param current    已下发但未确认的命令，null 表示无待确认命令
     */
    public record Ticket(String id, State state, String robot, String assignment, String reason,
                         int completed, Command current) {}
    /**
     * 某一时刻的完整不可变快照，是 V0 接口的响应体。
     *
     * @param run     本次运行标识（reset 时重新生成，旧运行的写请求会被拒绝）
     * @param version 数据版本，等于当前事件总数；也作为乐观锁，客户端写请求需带上所基于的版本
     * @param paused  是否暂停新派单
     * @param robots  车辆视图列表（按车队顺序）
     * @param tasks   任务视图列表（按创建顺序）
     * @param events  全部事件（按发生顺序的不可变副本）
     */
    public record Snapshot(UUID run, int version, boolean paused, List<Vehicle> robots,
                           List<Ticket> tasks, List<Event> events) {}
    /**
     * 一次写请求（创建任务或控制操作）。
     *
     * @param run       客户端认为所属的运行标识
     * @param version   客户端所基于的快照版本（事件总数）
     * @param requestId 幂等请求号；同一请求重发时必须带同一个 requestId
     * @param operation 操作名：create、reset、pause、resume、arm、disarm、offline、online、conflict
     * @param robot     车辆类操作的目标车辆编号；其他操作为 null
     */
    public record Input(UUID run, int version, UUID requestId, String operation, String robot) {}
    /** 派单器：按构造时指定的策略选车、生成等待原因（内存车队用）；本对象不再更换它。 */
    private final Dispatcher dispatcher;
    /** 全部任务，按创建顺序排列（T001、T002…），也是派单遍历顺序。 */
    private final List<Order> queue = new ArrayList<>();
    /** 全部事件日志，只追加；reset 时清空。其大小就是快照 version。 */
    private final List<Event> events = new ArrayList<>();
    /** 已成功处理的写请求：requestId → 当时请求内容，用于幂等重放和“同号不同内容”检测。 */
    private final Map<UUID, Input> requests = new HashMap<>();
    /** 车队（固定两辆模拟车），reset 时重建。 */
    private List<Robot> fleet;
    /** true 表示暂停新派单：只阻止把排队任务分配给车辆，不影响已在执行的任务推进。 */
    private boolean paused;
    /** 本次运行标识，reset 时重新生成；写请求的 run 必须与它一致。 */
    private UUID run;
    /** commands：命令号（C001…）计数器；assignments：分配号（D001…）计数器。两者都只增不减，reset 时归零。 */
    private int commands, assignments;

    /** 无参构造（Spring 与测试使用）：按默认的编号优先策略创建派单器，并立即建立初始场景。 */
    public Simulation() { this(Dispatcher.Strategy.ID); }

    /**
     * 指定选车策略的构造器。
     *
     * @param strategy 派单器使用的选车策略（ID 编号优先 / BATTERY 高电量优先）
     */
    public Simulation(Dispatcher.Strategy strategy) {
        dispatcher = new Dispatcher(strategy);
        reset();
    }

    /**
     * 重新开始一轮模拟（构造时也会调用）。
     *
     * <p>依次：生成新的运行标识 run（使所有旧运行的写请求因 run 不匹配而被拒绝）；
     * 重建两辆车——R001（电量 40，停在 P1）和 R002（电量 80，停在 P2），设备端模拟器回到初始状态；
     * 清空订单队列、已处理请求记录和事件日志；取消暂停；命令号与分配号计数器归零；
     * 最后写入一条 RESET 事件，使新运行的版本号从 1 开始。
     */
    private void reset() {
        run = UUID.randomUUID();
        fleet = List.of(new Robot("R001", 40, "P1"), new Robot("R002", 80, "P2"));
        queue.clear();
        requests.clear();
        events.clear();
        paused = false;
        commands = assignments = 0;
        recordEvent(null, null, null, "RESET", "模拟场景就绪");
    }

    /**
     * 追加一条事件日志。
     *
     * <p>seq 取当前事件数 + 1，保证从 1 开始连续；时间取当前时刻；
     * 订单、车辆、命令三个参数都可能为 null，非空时从订单中取任务号和分配号，
     * 从命令中取行程段、动作和命令号。本方法是 events 的唯一写入点，
     * 写入后 events.size() 自然加一，也就推进了快照 version。
     *
     * @param o       相关订单，可为 null
     * @param r       相关车辆，可为 null
     * @param c       相关命令，可为 null
     * @param type    事件类型代码
     * @param message 中文描述
     */
    private void recordEvent(Order o, Robot r, Command c, String type, String message) {
        events.add(new Event(events.size()+1, Instant.now(), o == null ? null : o.id,
            r == null ? null : r.id, o == null ? null : o.assignment(),
            c == null ? null : c.action().leg, c == null ? null : c.action(),
            c == null ? null : c.id(), type, message));
    }

    // HTTP 写入、定时器和快照共用同一把锁。版本只在业务事件发生时推进。
    /**
     * 所有写操作的唯一入口：校验 → 幂等判断 → 执行操作 → 立即尝试派单 → 返回最新快照。
     *
     * <p>处理顺序（任何一步抛异常都不会写入 requests，失败请求不会占用 requestId）：
     * <ol>
     *   <li>参数校验：requestId 或 operation 为空 → 400。</li>
     *   <li>幂等重放：该 requestId 之前已成功处理过，且本次 Input 与上次完全相同 → 直接返回当前快照，
     *       不重复执行任何业务动作（重放不要求 run/version 仍然有效）。</li>
     *   <li>冲突检查 → 409：requestId 已用过但内容不同（请求号被挪作他用）；
     *       run 与当前运行不一致（客户端基于已被 reset 的旧运行）；
     *       version 与当前事件数不一致（客户端基于过期快照，需要先重新拉取）。</li>
     *   <li>按 operation 执行：
     *       <ul>
     *         <li>{@code create}：生成新订单，编号为 "T" + 三位序号，序号取当前队列长度 + 1；
     *             状态 QUEUED，追加到队列尾部并记录 CREATE 事件（reset 后队列为空，编号重新从 T001 开始）。</li>
     *         <li>{@code reset}：调用 {@link #reset()} 重开一轮场景。</li>
     *         <li>{@code pause}/{@code resume}：设置 paused 标志并记录 DISPATCH 事件。</li>
     *         <li>其他（arm、disarm、offline、online、conflict）：按 robot 字段在车队中查找车辆，
     *             找不到 → 400；找到后交给 {@link #control(Robot, String)} 处理。</li>
     *       </ul>
     *   </li>
     *   <li>把 requestId → 本次 Input 记入 requests（作为幂等记录）。</li>
     *   <li>调用 {@link #dispatch()} 立即尝试给排队任务派车（此刻被暂停则不会派）。</li>
     *   <li>返回操作完成后的最新快照。</li>
     * </ol>
     *
     * @param in 写请求
     * @return 处理后的最新快照
     * @throws ResponseStatusException 400：参数缺失或车辆不存在；409：幂等冲突、运行或版本不匹配
     */
    public synchronized Snapshot apply(Input in) {
        if (in.requestId() == null || in.operation() == null) throw new ResponseStatusException(BAD_REQUEST);
        Input previous = requests.get(in.requestId());
        if (in.equals(previous)) return snapshot();
        if (previous != null || !run.equals(in.run()) || events.size() != in.version())
            throw new ResponseStatusException(CONFLICT);
        switch (in.operation()) {
            case "create" -> {
                Order o = new Order("T%03d".formatted(queue.size()+1));
                queue.add(o);
                recordEvent(o, null, null, "CREATE", "已受理 · A 取货 → B 送货");
            }
            case "reset" -> reset();
            case "pause", "resume" -> {
                paused = in.operation().equals("pause");
                recordEvent(null, null, null, "DISPATCH", paused ? "暂停新派单" : "恢复新派单");
            }
            default -> control(fleet.stream().filter(r -> r.id.equals(in.robot())).findFirst()
                .orElseThrow(() -> new ResponseStatusException(BAD_REQUEST)), in.operation());
        }
        requests.put(in.requestId(), in);
        dispatch();
        return snapshot();
    }

    /**
     * 派单循环：按队列创建顺序遍历所有处于 QUEUED 状态的任务，逐个尝试立即分配车辆。
     *
     * <p>对有可用车的排队任务依次完成：调用 {@code o.assign(...)} 把订单置为 ASSIGNED 并写入车辆编号和
     * 新的分配号 "D" + 三位序号（全局计数器 assignments 加一）、清空等待原因，把车辆绑定到该订单
     * （r.bound = o），记录 ASSIGN 事件（消息按策略写“按编号优先/高电量优先分配给…”），然后立刻调用
     * {@link #start(Robot)} 开始第一个动作。一次 dispatch 最多可连续派走两辆车（每个 QUEUED 任务各选一次车）。
     *
     * <p>对暂时派不出去的任务：暂停时不选车；否则用 {@link Dispatcher#choose(List)} 按策略选车。
     * 选不到车时生成原因——暂停为“已暂停新派单”，否则用 {@link Dispatcher#waiting(List)}
     * 汇总（如“两车均忙 · R001 占用 T001，R002 占用 T002”）。只有当原因文本与订单上次记录的不同，
     * 才写入 WAIT 事件，避免每秒 tick 重复写相同日志；随后用 {@code o.waitForRobot(reason)} 登记原因，
     * 订单保持 QUEUED 等待下次派单。
     */
    private void dispatch() {
        for (Order o : queue) {
            if (o.state() != QUEUED) continue;
            Robot r = paused ? null : dispatcher.choose(fleet).orElse(null);
            if (r == null) {
                String reason = paused ? "已暂停新派单" : dispatcher.waiting(fleet);
                if (!reason.equals(o.reason())) recordEvent(o, null, null, "WAIT", reason);
                o.waitForRobot(reason);
                continue;
            }
            o.assign(r.id, "D%03d".formatted(++assignments));
            r.bound = o;
            String policy = dispatcher.strategy() == Dispatcher.Strategy.BATTERY ? "高电量优先" : "编号优先";
            recordEvent(o, r, null, "ASSIGN", "按" + policy + "分配给 " + r.id);
            start(r);
        }
    }

    /**
     * 给一台已绑定订单的车辆下发它的下一个动作命令，并开始执行。
     *
     * <p>流程：取 r.bound 作为订单 o；调用 {@code o.begin("C" + 三位全局序号)} 生成命令
     * （动作取 {@code o.next()}，即按已完成动作数确定的下一个动作）并登记为在途命令、把订单置为 RUNNING；
     * 再把命令交给设备侧 {@code r.device.start(command)} 登记；最后记录 START 事件。
     *
     * <p>设备登记命令后要等后续的 {@link #tick()} 才会逐步推进耗时。
     * 本方法只在订单当前没有待确认命令（{@code o.current() == null}）时调用：新分配后的首次开始、
     * 上一个动作确认之后，或在线核对一致后补发下一动作；如果状态不允许，{@code o.begin()} 会抛异常。
     */
    private void start(Robot r) {
        Order o = r.bound;
        Command command = o.begin("C%03d".formatted(++commands));
        r.device.start(command);
        recordEvent(o, r, command, "START", command.action().label + " · 已开始");
    }

    /**
     * 定时推进器：Spring 定时任务，上一轮结束后间隔 1000 毫秒执行一次（fixedDelay = 1000）。
     * 每轮做两件事：依次推进每台车辆的设备侧执行进度，最后统一尝试派单。
     *
     * <p>对每台车（按车队顺序）：
     * <ol>
     *   <li>跳过离线、没有绑定订单、或订单状态不是 RUNNING 的车辆（例如 RECONCILING 冻结的任务不会被推进）。</li>
     *   <li>如果 {@code o.current() == null}（上一个动作已确认，但下一个动作还没下发），调用 {@link #start(Robot)}
     *       立即下发下一动作，然后跳过这辆车、进入下一辆——新命令的耗时从 0 开始计，
     *       要等下一轮 tick 才推进，所以两个动作之间至少间隔一个 tick（约 1 秒）。</li>
     *   <li>调用 {@code r.device.tick()} 让设备走一步，得到刚好完成的命令（未完成或静止时为 null）。</li>
     *   <li>用 {@code o.acknowledge(result)} 判断并消费这次回报：不是当前待确认命令（包括 result 为 null）
     *       时返回 false，直接跳过、等待下一轮；确认成功则记录 ACK 事件。</li>
     *   <li>若完成后订单进入终态 SUCCEEDED（刚完成的是 A4 卸货）：调用 {@code r.device.release()} 让设备清理任务，
     *       车辆绑定置空释放，记录 DONE 事件。</li>
     *   <li>否则若刚完成的是 A2（装货）且该车打开了 cutAfterLoad 故障注入开关：
     *       关闭开关并调用 {@link #disconnect(Robot)} 模拟“装货后失联”，订单随之变为 RECONCILING
     *       并保留绑定，本轮之后不会再推进它。</li>
     * </ol>
     *
     * <p>所有车辆处理完后调用 {@link #dispatch()}：刚释放的车辆可以马上投入下一单，
     * 排队中的任务也可在此刻被分配；但本轮新开始的命令不会在同一轮内继续推进。
     */
    @Scheduled(fixedDelay = 1000)
    public synchronized void tick() {
        for (Robot r : fleet) {
            Order o = r.bound;
            if (!r.online || o == null || o.state() != RUNNING) continue;
            if (o.current() == null) {
                start(r);
                continue;
            }
            Command result = r.device.tick();
            if (!o.acknowledge(result)) continue;
            recordEvent(o, r, result, "ACK", result.action().label + " · 成功确认");
            if (o.state() == SUCCEEDED) {
                r.device.release();
                r.bound = null;
                recordEvent(o, r, null, "DONE", "任务完成 · 释放 " + r.id);
            } else if (result.action() == Action.A2 && r.cutAfterLoad) {
                r.cutAfterLoad = false;
                disconnect(r);
            }
        }
        dispatch();
    }

    /**
     * 让一台车离线（失联）。
     *
     * <p>把车辆置为不在线；如果它绑定了订单，则调用 {@code o.freeze("失联，保留绑定和进度")}
     * 把订单冻结为 RECONCILING 并写入原因。
     * 关键约束：不释放订单绑定、不清空 {@code o.current()}、不改 completed、也不调用设备的 release()，
     * 设备侧的任务与进度原样保留，作为之后重新上线时核对的基础。
     * 最后记录 OFFLINE 事件（带任务时一并记录当前命令号）。
     *
     * <p>调用方：故障注入（A2 装货确认后）和手动 offline 操作。
     */
    private void disconnect(Robot r) {
        r.online = false;
        Order o = r.bound;
        if (o != null) {
            o.freeze("失联，保留绑定和进度");
        }
        recordEvent(o, r, o == null ? null : o.current(), "OFFLINE", r.id + " 离线");
    }

    /**
     * 处理针对单台车的控制操作。
     *
     * <ol>
     *   <li>{@code arm}/{@code disarm}：打开/关闭该车的“装货后断联”故障注入开关 cutAfterLoad，
     *       并记录 FAULT 事件。arm 只对之后发生的 A2 装货确认生效，本身不会立刻断联。</li>
     *   <li>{@code offline}：手动让车辆离线，直接走 {@link #disconnect(Robot)}。</li>
     *   <li>{@code online}/{@code conflict}：恢复在线并核对调度记录与设备报告是否一致：
     *       <ul>
     *         <li>先把车辆置为在线。</li>
     *         <li>若没有绑定订单：只记录 ONLINE 事件后返回（无任务可核对；车辆无绑定且设备无任务，
     *             下次派单即可参与）。</li>
     *         <li>有绑定订单时读取设备报告。{@code conflict} 操作会额外把报告中的 loaded 取反后
     *             作为本次核对依据——只影响这一次读取使用的副本，设备真实状态不变，
     *             下次读取恢复，用来模拟“设备上报与调度记录不一致”。</li>
     *         <li>调用 {@code o.reconcile(任务号, 已完成数, 载货状态, 在途命令)} 核对四项（任务号、动作进度、
     *             载荷是否符合进度约定、在途命令）。核对不一致时订单被冻结为 RECONCILING、原因写
     *             “快照冲突 · 请重新核对”，这里记录 CONFLICT 事件（消息附带设备报告），
     *             保持绑定、不改进度、不重新下发命令，等待再次执行核对。</li>
     *         <li>核对一致时清空原因、订单恢复 RUNNING，记录 MATCH 事件（说明已完成步数、
     *             载货/空载，以及下一步是“下一动作未开始”还是“接续原命令”）。若 {@code o.current() == null}，
     *             调用 {@link #start(Robot)} 立即下发下一动作；若 {@code o.current()} 不为 null，
     *             设备仍在执行原命令，不重发新命令，由定时器继续推进它。</li>
     *       </ul>
     *   </li>
     *   <li>其他操作名（包括拼写错误）一律抛出 400。</li>
     * </ol>
     *
     * @param r  目标车辆
     * @param op 操作名
     */
    private void control(Robot r, String op) {
        Order o = r.bound;
        switch (op) {
            case "arm", "disarm" -> {
                r.cutAfterLoad = op.equals("arm");
                recordEvent(o, r, null, "FAULT", r.cutAfterLoad ? "下次装货后断联" : "已撤销断联计划");
            }
            case "offline" -> disconnect(r);
            case "online", "conflict" -> {
                r.online = true;
                if (o == null) {
                    recordEvent(null, r, null, "ONLINE", r.id + " 恢复在线");
                    return;
                }
                Report report = r.device.read();
                // 仅污染本次读取，下一次可以重新查询模拟车的真实载荷。
                if (op.equals("conflict")) report = new Report(report.task(), report.completed(),
                    !report.loaded(), report.running(), report.position(), report.elapsed());
                if (!o.reconcile(report.task(), report.completed(), report.loaded(), report.running())) {
                    recordEvent(o, r, o.current(), "CONFLICT", "保持绑定 · " + report);
                    return;
                }
                boolean loaded = report.loaded();
                recordEvent(o, r, o.current(), "MATCH", "核对一致 · 已完成 " + o.completed() +
                    " 步 · " + (loaded ? "载货" : "空载") +
                    (o.current() == null ? " · 下一动作未开始" : " · 接续原命令"));
                if (o.current() == null) start(r);
            }
            default -> throw new ResponseStatusException(BAD_REQUEST);
        }
    }

    /**
     * 组装单台车的界面视图。
     *
     * <p>占用状态 occupancy：没有绑定订单为“空闲”；绑定了且订单处于 RECONCILING 为“核对中”；
     * 其余（RUNNING）为“已占用”。
     * 运动状态 motion：车辆离线为“离线”；设备没有执行中的命令为“静止”；
     * 否则显示设备正在执行的动作名称。
     *
     * @param r 车辆
     * @return 车辆视图，包含绑定任务号（无则 null）和设备原始报告
     */
    private Vehicle view(Robot r) {
        Report p = r.device.read();
        String occupancy = r.bound == null ? "空闲" : r.bound.state() == RECONCILING ? "核对中" : "已占用";
        String motion = !r.online ? "离线" : p.running() == null ? "静止" : p.running().action().label;
        return new Vehicle(r.id, r.battery, r.online, r.cutAfterLoad,
            r.bound == null ? null : r.bound.id, occupancy, motion, p);
    }

    /**
     * 生成当前状态的完整只读快照。
     *
     * <p>与 apply、tick 持有同一把锁，因此快照不会看到被并发修改的中间状态。
     * 版本号 version 取事件总数（等于最新事件序号），客户端下次写请求必须带上它；
     * 事件列表用 {@code List.copyOf} 拷贝为不可变副本，防止外部修改内部日志。
     * 快照由不可变 record 组成，生成后与后续状态变化隔离。
     *
     * @return 当前完整快照
     */
    public synchronized Snapshot snapshot() {
        return new Snapshot(run, events.size(), paused, fleet.stream().map(this::view).toList(),
            queue.stream().map(o -> new Ticket(o.id, o.state(), o.robot(), o.assignment(),
                o.reason(), o.completed(), o.current())).toList(), List.copyOf(events));
    }
}
