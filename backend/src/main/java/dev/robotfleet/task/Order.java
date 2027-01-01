package dev.robotfleet.task;

/**
 * 调度任务（取送单）及其动作定义。
 *
 * <p>一张订单代表一次完整的取送任务：车辆先前往 A 点、装货，再前往 B 点、卸货。
 * 订单由 {@code Simulation} 创建和推进；本类约束单张订单的状态迁移，选车与设备调用留给外层。
 *
 * <p>动作顺序固定为 {@code A1 -> A2 -> A3 -> A4}。{@link #next()} 用
 * {@code Action.values()[completed]} 按“已完成动作数”直接取下一个动作，
 * 因此 {@link Action} 枚举的声明顺序就是执行顺序，不能随意调整。
 */
public final class Order {
    /**
     * 订单状态机的五个状态。
     *
     * <ul>
     *   <li>{@code QUEUED}：已受理，尚未分配车辆，等待派车。</li>
     *   <li>{@code ASSIGNED}：已选定车辆并生成分配号，但第一个动作还没有开始。
     *       这是瞬时过渡态：{@code Simulation.dispatch()} 设置完会立即调用 {@code start()} 转为 {@code RUNNING}。</li>
     *   <li>{@code RUNNING}：车辆正在执行当前动作。</li>
     *   <li>{@code RECONCILING}：车辆失联，或设备上报的状态与调度记录不一致。
     *       任务被冻结，但保留车辆绑定和已完成进度，等待车辆恢复在线后重新核对。</li>
     *   <li>{@code SUCCEEDED}：最后一个动作 {@code A4}（卸货）已确认完成，车辆已释放，是任务的终态。</li>
     * </ul>
     */
    public enum State { QUEUED, ASSIGNED, RUNNING, RECONCILING, SUCCEEDED }

    /**
     * 一张订单需要依次执行的四个动作（一次取送的全过程）。
     *
     * <p>每个动作带三项属性：所属行程段 {@code leg}、中文名称 {@code label}、
     * 模拟设备完成它所需要的 tick 数 {@code ticks}（V0 定时器每秒 1 个 tick，相当于模拟耗时）。
     *
     * <ul>
     *   <li>{@code A1}：第一段行程 L1——从车辆当前停车点前往 A 点取货（6 tick）。</li>
     *   <li>{@code A2}：第一段行程 L1——在 A 点装货（4 tick）。</li>
     *   <li>{@code A3}：第二段行程 L2——从 A 点前往 B 点送货（8 tick）。</li>
     *   <li>{@code A4}：第二段行程 L2——在 B 点卸货（4 tick），完成后任务结束。</li>
     * </ul>
     *
     * <p>注意：枚举的声明顺序（ordinal 值 0、1、2、3）同时被当作“第几步动作”使用，
     * {@code VirtualRobot.start()} 会校验命令的动作序号与设备已完成步数一致。
     */
    public enum Action {
        A1("L1", "前往 A", 6), A2("L1", "装货", 4),
        A3("L2", "前往 B", 8), A4("L2", "卸货", 4);

        /**
         * leg 为所属行程段代码：{@code L1} 是取货段（前往 A + 装货），{@code L2} 是送货段（前往 B + 卸货）；
         * label 为动作的中文显示名，用于事件消息和界面展示。
         */
        public final String leg, label;
        /** 模拟设备完成该动作需要的 tick 数（每 tick 约 1 秒）。 */
        public final int ticks;
        /** 仅由上面的枚举常量调用，把三项属性写入对应字段。 */
        Action(String leg, String label, int ticks) {
            this.leg = leg;
            this.label = label;
            this.ticks = ticks;
        }
    }

    /**
     * 一条下发给设备侧（{@code VirtualRobot}）的动作命令。
     *
     * <p>用 record 定义，相等性按所有字段逐一比较：调度端正是通过比较
     * “设备返回的命令是否等于订单当前未确认的命令”来判断该动作是否完成。
     *
     * @param id     命令号，格式 {@code C001}，由 {@code Simulation} 全局递增生成；
     *               同一动作重传时必须复用同一个命令号，设备据此识别重复下发并幂等处理
     * @param task   命令所属的订单号
     * @param action 本命令要求设备执行的动作
     */
    public record Command(String id, String task, Action action) {}

    /** 订单号，格式 {@code T001}，按创建顺序编号（reset 后重新从 T001 开始）。 */
    public final String id;
    /** 当前状态，新订单从 {@code QUEUED} 开始。 */
    private State state = State.QUEUED;
    /**
     * robot：已分配车辆的编号（如 R001），未分配时为 null；
     * assignment：分配号，格式 {@code D001}，每发生一次“订单-车辆”分配递增一个，未分配时为 null；
     * reason：当前等待或异常的原因文本（如“两车均忙”“失联，保留绑定和进度”），空串表示没有原因。
     */
    private String robot, assignment, reason = "";
    /** 已确认完成的动作数（0~4）。它既是进度，也是 {@link #next()} 取下一个动作的下标。 */
    private int completed;
    /** 已下发但尚未确认完成的命令；null 表示当前没有待确认的命令（下一个动作还没开始）。 */
    private Command current;

    /** @param id 订单号，如 T001 */
    public Order(String id) { this.id = id; }

    /** 从已锁定的持久化记录还原在途动作，不下发命令或推断设备已完成。 */
    public static Order restoreRunning(String id, String robot, String assignment, int steps, String commandId) {
        if (steps < 0 || steps >= Action.values().length || commandId == null || commandId.isBlank())
            throw new IllegalArgumentException("在途任务进度或命令号无效");
        Order order = new Order(id);
        order.assign(robot, assignment);
        order.completed = steps;
        order.begin(commandId);
        return order;
    }
    /**
     * 返回下一个要执行的动作，即第 {@code completed} 个动作（已完成 0 步时是 A1，1 步时是 A2，依此类推）。
     * 只应在 {@code completed < 4} 时调用。
     */
    public Action next() { return Action.values()[completed]; }

    public State state() { return state; }
    public String robot() { return robot; }
    public String assignment() { return assignment; }
    public String reason() { return reason; }
    public int completed() { return completed; }
    public Command current() { return current; }

    public void waitForRobot(String reason) {
        if (state != State.QUEUED) throw new IllegalStateException("只有排队任务可以等待派车");
        this.reason = reason;
    }

    public void assign(String robot, String assignment) {
        if (state != State.QUEUED) throw new IllegalStateException("任务已经分配");
        if (robot == null || robot.isBlank() || assignment == null || assignment.isBlank())
            throw new IllegalArgumentException("车辆号和分配号不能为空");
        this.robot = robot;
        this.assignment = assignment;
        reason = "";
        state = State.ASSIGNED;
    }

    public Command begin(String commandId) {
        if ((state != State.ASSIGNED && state != State.RUNNING) || current != null)
            throw new IllegalStateException("当前不能开始新动作");
        current = new Command(commandId, id, next());
        state = State.RUNNING;
        return current;
    }

    /** 只消费当前命令的一次成功回报。核对期间保留原命令和进度。 */
    public boolean acknowledge(Command result) {
        if (state != State.RUNNING || current == null || !current.equals(result)) return false;
        completed++;
        current = null;
        if (result.action() == Action.A4) state = State.SUCCEEDED;
        return true;
    }

    /** 比对同一设备快照的任务、动作进度、载荷及在途命令。 */
    public boolean reconcile(String task, int steps, boolean loaded, Command running) {
        requireActive();
        if (!id.equals(task) || completed != steps || loaded != (completed >= 2)
                || !java.util.Objects.equals(current, running)) {
            freeze("快照冲突 · 请重新核对");
            return false;
        }
        reason = "";
        state = State.RUNNING;
        return true;
    }

    public void freeze(String reason) {
        requireActive();
        this.reason = reason;
        state = State.RECONCILING;
    }

    private void requireActive() {
        if (state != State.RUNNING && state != State.RECONCILING)
            throw new IllegalStateException("任务尚未执行或已经结束");
    }
}
