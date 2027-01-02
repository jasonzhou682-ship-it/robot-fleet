package dev.robotfleet.dispatch.application;

import dev.robotfleet.delivery.persistence.DeliveryMapper;
import dev.robotfleet.dispatch.Dispatcher.Strategy;
import dev.robotfleet.dispatch.model.Instruction;
import dev.robotfleet.dispatch.persistence.DispatchMapper;
import dev.robotfleet.dispatch.persistence.DispatchMapper.Binding;
import dev.robotfleet.dispatch.persistence.DispatchMapper.Event;
import dev.robotfleet.dispatch.persistence.DispatchMapper.Task;
import dev.robotfleet.dispatch.persistence.DispatchMapper.Vehicle;
import dev.robotfleet.task.Order;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

import static dev.robotfleet.task.Order.State.QUEUED;
import static dev.robotfleet.task.Order.State.RUNNING;
import static dev.robotfleet.task.Order.State.SUCCEEDED;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.NOT_FOUND;

/**
 * 持久化模式（仅 {@code mysql} profile）的核心派单服务：建单、分配、开始动作、处理确认回报。
 *
 * <p>类级事务隔离级别为 READ COMMITTED。所有写操作遵循同一加锁顺序“先锁任务行，再锁车辆行”，
 * 并在锁内用条件更新（校验 version 或状态）和受影响行数校验保证并发安全；事务中不做任何网络投递
 * （命令只写入 device_command 和 outbox，由 MQTT 网关另行领取发送）。
 *
 * <p>两种运行形态由 {@link #gateway} 是否为空决定：
 * <ul>
 *   <li>仅 mysql：{@code gateway == null}、投递方式为 {@code MANUAL}，由调用方通过 {@code /simulation/confirm}
 *       原样回传当前命令来逐步确认（手动模拟设备）。</li>
 *   <li>mysql + mqtt：{@code gateway} 为本实例启动时生成的 UUID、投递方式为 {@code MQTT}，
 *       手动确认被禁止，只能由设备结果回报（{@link #receive}）推进。</li>
 * </ul>
 */
@Service
@Profile("mysql")
@Transactional(isolation = Isolation.READ_COMMITTED)
public class DispatchService {
    /**
     * 任务详情响应：任务行、当前有效分配、当前待确认命令和任务事件列表。
     *
     * @param task    任务行（状态、进度、当前命令号、版本）
     * @param binding 当前有效分配（无分配为 null）
     * @param current 当前待确认命令（任务没有在途命令时为 null）
     * @param events  该任务的全部事件（按 event_id 升序）
     */
    public record View(Task task, Binding binding, Instruction current, List<Event> events) {}
    /** 派单数据访问（任务、车辆、分配、命令、事件）。 */
    private final DispatchMapper db;
    /** 交付数据访问（车辆交付状态、设备链路与收件箱）。 */
    private final DeliveryMapper delivery;
    /** 本后端实例的网关 UUID；仅 MQTT 模式下非空，用于区分链路归属和决定能否手动确认。 */
    private final String gateway;
    /** 命令的投递方式：{@code MANUAL}（手动确认）或 {@code MQTT}（设备投递）。 */
    private final String transport;
    /** 选车策略，来自配置项 {@code fleet.strategy}，默认 {@code ID}（编号优先）。 */
    private final Strategy strategy;

    /**
     * 读取运行配置并确定运行形态：是否启用 mqtt profile 决定网关是否分配以及投递方式；
     * {@code fleet.strategy} 决定选车策略（同时会影响数据库候选车辆查询的排序）。
     */
    public DispatchService(DispatchMapper db, DeliveryMapper delivery, Environment environment) {
        this.db = db;
        this.delivery = delivery;
        strategy = environment.getProperty("fleet.strategy", Strategy.class, Strategy.ID);
        gateway = environment.matchesProfiles("mqtt") ? id() : null;
        transport = gateway == null ? "MANUAL" : "MQTT";
    }

    /** 只读查询全部车辆的交付状态（链路按本网关过滤，手动模式下链路列为空）。 */
    @Transactional(readOnly = true)
    public List<DeliveryMapper.RobotStatus> robots() { return delivery.robots(gateway); }

    /** @return 本实例的网关 UUID；未启用 MQTT 时为 null */
    public String gateway() { return gateway; }
    /** @return 当前选车策略（ID / BATTERY） */
    public Strategy strategy() { return strategy; }

    /** 生成新的随机 UUID 字符串（用作分配号、命令号、网关标识等）。 */
    private static String id() { return UUID.randomUUID().toString(); }

    /**
     * 校验条件更新/插入的受影响行数必须恰好为 1，否则抛出 409“派单记录已变化”。
     * 用于乐观并发保护：版本或状态不符导致条件更新没命中预期行时立即让整个事务回滚（普通 INSERT 遇唯一约束冲突会直接抛异常，不走这里）。
     */
    private static void requireOne(int rows) {
        if (rows != 1) throw new ResponseStatusException(CONFLICT, "派单记录已变化");
    }

    /** 校验任务存在，不存在抛 404“任务不存在”。 */
    private static Task existing(Task task) {
        if (task == null) throw new ResponseStatusException(NOT_FOUND, "任务不存在");
        return task;
    }

    /**
     * 查询单个任务详情（在 REPEATABLE_READ 只读事务内保证几项数据来自同一快照）。
     * 若任务有当前命令号则查出处于 PENDING 的命令转为 {@link Instruction}（不是 PENDING 时为 null），
     * 同时返回有效分配和全部事件。
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public View get(String taskId) {
        Task task = existing(db.find(taskId));
        Instruction current = task.currentCommand() == null ? null : db.pending(task.currentCommand());
        return new View(task, db.binding(taskId), current, db.events(taskId));
    }

    /** 只读查询最近 100 张任务（按创建时间、任务号倒序）。 */
    @Transactional(readOnly = true)
    public List<Task> recent() { return db.recent(); }

    /**
     * 幂等受理一张新取送单（状态 QUEUED），返回最新任务详情。
     *
     * <p>幂等由请求键保证：{@code requestId} 是客户端生成的 UUID（HTTP 头 Idempotency-Key），
     * 库表 transport_task.request_key 上有唯一约束。{@code db.create} 用 “INSERT ... ON DUPLICATE KEY UPDATE”
     * 插入候选任务号，重复请求不会插入新行也不会报错；随后按请求键查回任务号——如果查到的不是本次的候选号，
     * 说明之前已经建过单，直接返回原任务。只有真正首次创建（候选任务号生效）时才写入一条 CREATE 事件
     * （task_version = 0）。requestId 为空返 400。
     */
    public View create(UUID requestId) {
        if (requestId == null) throw new ResponseStatusException(BAD_REQUEST, "缺少请求号");
        String candidate = id();
        db.create(candidate, requestId.toString());
        String taskId = db.byRequest(requestId.toString());
        if (candidate.equals(taskId)) requireOne(db.event(taskId, 0, "CREATE", null, null));
        return get(taskId);
    }

    // 所有写操作都先锁任务，再锁车辆。锁内没有网络投递。
    /**
     * 手动派单：把一个排队中的任务分配给最合适的可用车辆，并立即开始第一个动作（A1）。
     *
     * <p>流程（全部在一个事务内）：
     * <ol>
     *   <li>{@code lockTask} 用 FOR UPDATE 锁住任务行；不存在 → 404；状态不是 QUEUED → 409“任务已分配”
     *       （防止同一任务被并发分配两次，唯一约束 active_assignment.task_id 再兜底）。</li>
     *   <li>{@code db.candidate(gateway, batteryFirst)} 选出并锁住（FOR UPDATE）一辆可分配的车辆：
     *       在线、未占用、空载；MQTT 模式下还要求有本网关的、已核对（matched）且 3 秒内验证过的链路。
     *       排序规则与 {@code Dispatcher} 一致：编号优先按 robot_id 升序，高电量优先按 battery 降序再按编号。
     *       没有候选车时直接返回当前详情（binding 为 null，任务保持 QUEUED）。</li>
     *   <li>用 {@code Order} 做状态迁移：新订单 {@code assign(车辆, 分配号)} 进入 ASSIGNED；
     *       写入 active_assignment 有效分配（任务和车辆各有唯一约束，保证同一时刻最多一条有效分配），
     *       用带版本的条件更新把车辆置为 occupied=true、loaded=false，写 ASSIGN 事件（带策略名，版本 +1）。</li>
     *   <li>调用 {@link #start} 生成第一条命令并写入待发消息。</li>
     *   <li>返回任务最新详情。</li>
     * </ol>
     *
     * @param taskId 要分配的任务号
     * @return 分配后的任务详情（无车可派时 binding 为 null）
     */
    public View dispatch(String taskId) {
        Task task = existing(db.lockTask(taskId));
        if (task.status() != QUEUED) throw new ResponseStatusException(CONFLICT, "任务已分配");
        Vehicle robot = db.candidate(gateway, strategy == Strategy.BATTERY);
        if (robot == null) return get(taskId);

        Binding binding = new Binding(id(), taskId, robot.robotId());
        Order order = new Order(taskId);
        order.assign(robot.robotId(), binding.assignmentId());
        requireOne(db.bind(binding));
        requireOne(db.updateRobot(robot, true, false));
        requireOne(db.assigned(binding, task.version() + 1, strategy.name()));
        start(task, binding, order);
        return get(taskId);
    }

    /**
     * 为一台已绑定的订单开始下一个动作：登记命令、推进任务、生成待发消息。
     *
     * <p>具体步骤：
     * <ol>
     *   <li>{@code order.begin(随机 UUID)} 为下一个动作（按已完成步数取 A1~A4）生成在途命令，订单进入 RUNNING；</li>
     *   <li>组装 {@link Instruction}（命令号、任务号、分配号、车辆号、动作）；</li>
     *   <li>{@code db.updateTask} 带版本条件更新任务状态/已完成数/当前命令（version + 1）；</li>
     *   <li>{@code db.command} 插入一条 PENDING 的 device_command（记录投递方式 transport）；</li>
     *   <li>{@code db.enqueue} 插入 outbox 待发消息（消息体为该命令的 JSON）；</li>
     *   <li>{@code db.event} 写入一条 PENDING 事件（task_version 为更新前的版本 + 1，带分配号与命令号）。</li>
     * </ol>
     * 命令和待发消息在同一事务中写入；只有 MQTT 模式的命令会被网关投递。
     */
    private void start(Task task, Binding binding, Order order) {
        Order.Command next = order.begin(id());
        Instruction cmd = new Instruction(next.id(), order.id, order.assignment(), order.robot(), next.action());
        requireOne(db.updateTask(task, order.state(), order.completed(), next.id()));
        requireOne(db.command(cmd, transport));
        requireOne(db.enqueue(id(), cmd));
        requireOne(db.event(order.id, task.version() + 1, "PENDING", binding, next.id()));
    }

    /**
     * 禁止在 MQTT 模式绕过设备回报推进任务。
     *
     * <p>手动确认入口（{@code POST /api/v1/dispatch/simulation/confirm}）：仅在非 MQTT 模式
     * （投递方式 MANUAL）下可用，把调用方原样回传的命令当作设备成功回报推进任务；
     * MQTT 模式下返回 409“请等待设备回报”，避免绕过真实设备回报。
     *
     * @param result 调用方回传的命令（通常取自任务详情的 current 字段）
     * @return 推进后的任务详情
     */
    public View confirm(Instruction result) {
        if (gateway != null) throw new ResponseStatusException(CONFLICT, "请等待设备回报");
        return complete(result, null, null);
    }

    /**
     * 设备结果回报入口（由 {@code MqttGateway} 在收到合法 /result 消息后调用）：
     * 非 MQTT 模式或缺少会话号/事件号返回 400，然后走 {@link #complete} 统一校验并推进。
     *
     * @param result  设备完成的命令标识
     * @param session 设备会话标识
     * @param event   设备事件唯一号（收件箱去重键）
     * @return 推进后的任务详情
     */
    public View receive(Instruction result, UUID session, UUID event) {
        if (gateway == null || session == null || event == null) throw new ResponseStatusException(BAD_REQUEST);
        return complete(result, session, event);
    }

    /**
     * 确认一次动作完成并推进任务（手动确认和 MQTT 设备回报的共同核心，在一个事务内）。
     *
     * <p>处理步骤：
     * <ol>
     *   <li>校验命令标识五个字段（taskId/commandId/assignmentId/robotId/actionId）都不为空，否则 400“缺少命令标识”。</li>
     *   <li>锁任务行；不存在 404；如果任务不在 RUNNING 或当前命令号与回报的 commandId 不同，
     *       说明这是重复或过期的回报：直接返回当前详情，不推进也不报错。</li>
     *   <li>核对有效分配存在且车辆、分配号与回报一致，否则 409“车辆或分配号不符”。</li>
     *   <li>锁车辆行；要求车辆在线、已占用，并且载货状态与任务进度相符（completed >= 2 即应载货），
     *       否则 409“车辆状态需要核对”。</li>
     *   <li>用 {@code Order.restoreRunning} 按数据库进度还原在途订单，再 {@code acknowledge} 消费回报：
     *       命令号/任务号/动作不符返回 false → 409“动作不符”。</li>
     *   <li>MQTT 模式下额外要求：链路属于本网关、会话号与回报一致、fresh（3 秒内）、matched，
     *       并且当前命令的待发消息领取次数 >= 1（确实投递过）；然后 {@code delivery.receive} 写入收件箱
     *       （(robot_id, event_id) 去重，同命令唯一），返回行数必须为 1（重复事件会冲突回滚）。</li>
     *   <li>{@code db.confirm} 把该命令置为 SUCCEEDED（条件更新：全部标识字段匹配、PENDING、投递方式匹配）；
     *       {@code db.finishMessage} 把 outbox 消息标记为已处理。</li>
     *   <li>写 ACK 事件（task_version = 原版本 + 1）。</li>
     *   <li>条件更新车辆：未完成任务保持占用，载货状态为 {@code completed >= 2}；任务完成（SUCCEEDED）
     *       则释放占用并空载。</li>
     *   <li>若任务已完成（刚确认 A4）：更新任务为 SUCCEEDED、completed=4、当前命令置空，删除有效分配
     *       （release），写 DONE 事件；否则调用 {@link #start} 为下一动作建命令并继续。</li>
     * </ol>
     *
     * @param result  回传的命令
     * @param session 设备会话标识（手动确认时为 null）
     * @param event   设备事件唯一号（手动确认时为 null）
     * @return 任务最新详情
     */
    private View complete(Instruction result, UUID session, UUID event) {
        if (result.taskId() == null || result.commandId() == null || result.assignmentId() == null
                || result.robotId() == null || result.actionId() == null)
            throw new ResponseStatusException(BAD_REQUEST, "缺少命令标识");
        Task task = existing(db.lockTask(result.taskId()));
        if (task.status() != RUNNING || !task.currentCommand().equals(result.commandId())) return get(task.taskId());
        Binding binding = db.binding(task.taskId());
        if (binding == null || !binding.robotId().equals(result.robotId())
                || !binding.assignmentId().equals(result.assignmentId()))
            throw new ResponseStatusException(CONFLICT, "车辆或分配号不符");
        Vehicle robot = db.lockRobot(binding.robotId());
        if (!robot.online() || !robot.occupied() || robot.loaded() != (task.completed() >= 2))
            throw new ResponseStatusException(CONFLICT, "车辆状态需要核对");
        Order order = Order.restoreRunning(task.taskId(), robot.robotId(), binding.assignmentId(),
                task.completed(), task.currentCommand());
        if (!order.acknowledge(new Order.Command(result.commandId(), result.taskId(), result.actionId())))
            throw new ResponseStatusException(CONFLICT, "动作不符");

        if (gateway != null) {
            var link = delivery.link(robot.robotId());
            if (link == null || !gateway.equals(link.gatewayId()) || !session.toString().equals(link.sessionId())
                    || !link.fresh() || !link.matched() || delivery.progress(robot.robotId()).attempts() < 1)
                throw new ResponseStatusException(CONFLICT, "设备会话未核对");
            requireOne(delivery.receive(robot.robotId(), event.toString(), session.toString(), result.commandId()));
        }
        requireOne(db.confirm(result, transport));
        requireOne(db.finishMessage(result.commandId()));
        long version = task.version() + 1;
        requireOne(db.event(order.id, version, "ACK", binding, result.commandId()));
        boolean done = order.state() == SUCCEEDED;
        requireOne(db.updateRobot(robot, !done, !done && order.completed() >= 2));
        if (done) {
            requireOne(db.updateTask(task, order.state(), order.completed(), null));
            requireOne(db.release(binding));
            requireOne(db.event(order.id, version, "DONE", binding, result.commandId()));
        } else {
            start(task, binding, order);
        }
        return get(order.id);
    }
}
