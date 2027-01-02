package dev.robotfleet.delivery.application;

import dev.robotfleet.delivery.model.RobotState;
import dev.robotfleet.delivery.persistence.DeliveryMapper;
import dev.robotfleet.delivery.persistence.DeliveryMapper.Progress;
import dev.robotfleet.dispatch.application.DispatchService;
import dev.robotfleet.dispatch.model.Instruction;
import dev.robotfleet.dispatch.persistence.DispatchMapper;
import dev.robotfleet.task.Order.Action;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 机器人会话与链路核对服务（仅 {@code mysql & mqtt} 同时激活时注册）。
 *
 * <p>负责 MQTT 模式下“车是否真的在线且状态一致”的判断：把设备回复的状态快照（{@link RobotState}）
 * 与数据库里的在途进度逐项核对，维护 robot_link 链路行、记录离线/冲突/恢复/重连历史，
 * 并负责待发消息的条件领取（含领取次数的重试历史）。
 */
@Service
@Profile("mysql & mqtt")
public class RobotSessions {
    /** 派单数据访问（锁车辆行用）。 */
    private final DispatchMapper db;
    /** 交付数据访问（链路、进度、历史、领取）。 */
    private final DeliveryMapper delivery;
    /** 派单服务：提供当前网关标识。 */
    private final DispatchService service;

    public RobotSessions(DispatchMapper db, DeliveryMapper delivery, DispatchService service) {
        this.db = db;
        this.delivery = delivery;
        this.service = service;
    }

    /**
     * 校验设备上报的载荷与位置是否符合某个动作完成时应有的状态（静态证据校验）。
     *
     * <p>载荷：A2（装货）与 A3（送货途中）完成时车上有货，其余（A1、A4）完成时为空载。
     * 位置：动作序号小于 2（A1、A2，位于取货段）时应停在 A 点；序号大于等于 2（A3、A4，送货段）时应停在 B 点。
     * 动作或载荷为空直接返回 false。
     *
     * @param action   设备报告最后完成的动作
     * @param loaded   设备报告的载货状态
     * @param position 设备报告的位置
     * @return 载荷和位置都符合该动作完成时的预期才为 true
     */
    public static boolean evidence(Action action, Boolean loaded, String position) {
        if (action == null || loaded == null) return false;
        return loaded == (action == Action.A2 || action == Action.A3)
                && (action.ordinal() < 2 ? "A" : "B").equals(position);
    }

    // 快照只判定能否继续投递。即使设备已完成当前命令，仍需原结果才能推进。
    /**
     * 判断一次设备状态快照是否与数据库记录的在途进度一致（只用于决定能否继续投递/是否判为冲突，不代表动作成功）。
     *
     * <p>规则：
     * <ol>
     *   <li>如果设备报告了最后执行的命令 {@code last}：命令号不能为空、车辆号必须与上报车辆一致，
     *       并且该命令动作完成时的载荷/位置证据必须成立（{@link #evidence}），否则不一致。</li>
     *   <li>计算 {@code idle}：设备没有 last 时必须空载且停在初始停车点（R001→P1，R002→P2）；
     *       有 last 时必须刚完成 A4（卸货），才算空闲。</li>
     *   <li>数据库没有在途进度（progress 为 null）：只有设备空闲才算一致。</li>
     *   <li>有在途进度：投递方式必须是 MQTT；若任务尚未开始（completed=0）且设备空闲，
     *       要求设备没有 last（还没执行过命令），或 last 属于别的任务（当前任务尚未在设备上执行过），
     *       这样空闲车辆才能接新任务。</li>
     *   <li>否则 last 不能为空，且任务号、分配号与进度一致。</li>
     *   <li>令 steps = 设备最后完成动作的序号 + 1（即设备认为已完成的动作数）：
     *       要么 steps 等于数据库 completed 且 last 的命令号是上一动作命令（previousCommand），
     *       要么 steps 等于 completed + 1 且 last 的命令号正是当前命令（currentCommand）并且该命令已投递过（attempts > 0）。
     *       两种情况都算快照一致，但后一种仍然必须等原结果回报才能推进任务。</li>
     * </ol>
     */
    static boolean matches(RobotState state, Progress progress) {
        Instruction last = state.last();
        if (last != null && (last.commandId() == null || !state.robotId().equals(last.robotId())
                || !evidence(last.actionId(), state.loaded(), state.position()))) return false;
        boolean idle = last == null ? Boolean.FALSE.equals(state.loaded())
                && (("R001".equals(state.robotId()) && "P1".equals(state.position()))
                    || ("R002".equals(state.robotId()) && "P2".equals(state.position())))
                : last.actionId() == Action.A4;
        if (progress == null) return idle;
        if (!"MQTT".equals(progress.transport())) return false;
        if (progress.completed() == 0 && idle)
            return last == null || !progress.taskId().equals(last.taskId());
        if (last == null || !progress.taskId().equals(last.taskId())
                || !progress.assignmentId().equals(last.assignmentId())) return false;
        int steps = last.actionId().ordinal() + 1;
        return (steps == progress.completed() && last.commandId().equals(progress.previousCommand()))
                || (steps == progress.completed() + 1 && last.commandId().equals(progress.currentCommand())
                    && progress.attempts() > 0);
    }

    /**
     * 处理一次已通过挑战号验证的设备状态快照（由 {@code MqttGateway.messageArrived} 收到 /state 回复后调用）。
     *
     * <p>在 READ_COMMITTED 事务内依次：
     * <ol>
     *   <li>基本校验：sessionId 非空、seq 至少为 1，并 {@code lockRobot} 锁定该车（不存在则直接返回）；</li>
     *   <li>读取已有链路行：同一会话且 seq 不大于上次（过期或重复快照）直接忽略；</li>
     *   <li>读取在途进度，用 {@link #matches} 判断本次快照是否一致（matched）；</li>
     *   <li>按变化写异常历史：之前已不新鲜（非 fresh 且非 offline）写 OFFLINE；不一致时若之前无链路、
     *       之前一致、之前离线或之前不新鲜则写 CONFLICT（避免重复写同样的冲突）；一致且之前有链路时，
     *       若之前不一致/不新鲜/离线写 RECOVERED，否则若会话或网关变了写 RECONNECTED；</li>
     *   <li>{@code delivery.record} 覆盖链路行（记录网关、会话、序号、核对时间、matched，并清除离线标记）；</li>
     *   <li>判定 missing：一致、有在途进度、已领取次数 >= 4（自动重试耗尽）、设备上报的 missingCommand
     *       正是当前命令号，并且设备最后完成的命令不是当前命令——即设备明确表示“查不到该命令的结果”；</li>
     *   <li>{@code delivery.evidence} 把上报的位置、载荷和 missing 命令号写入链路行，供界面和人工核对使用。</li>
     * </ol>
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void verify(RobotState state) {
        if (state.sessionId() == null || state.seq() < 1 || db.lockRobot(state.robotId()) == null) return;
        String session = state.sessionId().toString();
        var previous = delivery.link(state.robotId());
        if (previous != null && session.equals(previous.sessionId()) && state.seq() <= previous.stateSeq()) return;
        var progress = delivery.progress(state.robotId());
        boolean matched = matches(state, progress);
        if (previous != null && !previous.fresh() && !previous.offline())
            delivery.history(state.robotId(), "OFFLINE");
        if (!matched) {
            if (previous == null || previous.matched() || previous.offline() || !previous.fresh())
                delivery.history(state.robotId(), "CONFLICT");
        } else if (previous != null) {
            if (!previous.matched() || !previous.fresh() || previous.offline())
                delivery.history(state.robotId(), "RECOVERED");
            else if (!session.equals(previous.sessionId()) || !service.gateway().equals(previous.gatewayId()))
                delivery.history(state.robotId(), "RECONNECTED");
        }
        delivery.record(state.robotId(), service.gateway(), session, state.seq(), matched);
        // 已报告完成当前动作时，即使缺少结果记录也不得据此补发。
        boolean missing = matched && progress != null && progress.attempts() >= 4
                && progress.currentCommand().equals(state.missingCommand())
                && (state.last() == null || !progress.currentCommand().equals(state.last().commandId()));
        delivery.evidence(state, missing ? state.missingCommand() : null);
    }

    /**
     * 检查车辆链路是否超时或已断开：锁车后读取链路行，若链路存在且未离线，
     * 并且（调用方告知已断链 {@code disconnected}，或 {@code fresh} 为 false 即超过 3 秒没有新快照），
     * 就把它标记离线（{@code delivery.disconnect} 返回 1 表示由在线变离线），并写一条 OFFLINE 历史。
     * 只改链路状态，不解除任务绑定、不清空进度。
     *
     * @param robot        车辆编号
     * @param disconnected true 表示 MQTT 连接已断，立即判离线；false 表示只在链路新鲜度超时后判离线
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void checkTimeout(String robot, boolean disconnected) {
        db.lockRobot(robot);
        var link = delivery.link(robot);
        if (link != null && !link.offline() && (disconnected || !link.fresh())
                && delivery.disconnect(robot) == 1)
            delivery.history(robot, "OFFLINE");
    }

    /**
     * 领取一条到期的待发消息（原子占用）：条件更新 outbox（{@code delivery.claim} 带并发与条件保护）成功返回 1，
     * 失败返回 false；领取成功再补写 RETRY 历史（若本次不是首次领取），返回 true。
     * 两个写操作在同一事务中，事务提交后调用方才可发布消息。
     *
     * @param message 到期消息（来自 {@code delivery.due}）
     * @param gateway 本网关实例标识
     * @return 是否成功领取
     */
    @Transactional
    public boolean claim(DeliveryMapper.Message message, String gateway) {
        if (delivery.claim(message, gateway) != 1) return false;
        delivery.retry(message.messageId());
        return true;
    }
}
