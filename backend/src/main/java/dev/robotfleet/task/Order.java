package dev.robotfleet.task;

import java.util.Objects;

/**
 * 调度任务（取送单）及其动作定义。
 *
 * <p>一张订单代表一次完整的取送任务：车辆先前往 A 点、装货，再前往 B 点、卸货。
 * 订单由 {@code Simulation}（内存模拟）或 {@code DispatchService}（MySQL 持久化）创建和推进；
 * 本类约束单张订单的状态迁移（等待 → 分配 → 开始 → 确认 → 完成/冻结/核对）、动作顺序和命令生命周期，
 * 选车、设备调用和持久化都留给外层。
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
     *       这是过渡态：{@code assign()} 之后紧接着由 {@code begin()} 置为 {@code RUNNING}；
     *       内存模拟和持久化模式都只在同一临界区/事务内短暂经过它，不会写进数据库。</li>
     *   <li>{@code RUNNING}：车辆正在执行当前动作（或动作已确认、下一动作待下发）。</li>
     *   <li>{@code RECONCILING}：车辆失联，或设备上报的状态与调度记录不一致。
     *       任务被冻结，但保留车辆绑定和已完成进度，等待车辆恢复在线后重新核对。
     *       仅内存模拟会出现，持久化模式由机器人会话的 matched/offline 状态表达。</li>
     *   <li>{@code SUCCEEDED}：最后一个动作 {@code A4}（卸货）已确认完成，车辆已释放，是任务的终态。</li>
     * </ul>
     *
     * <p>数据库 {@code transport_task} 表的 CHECK 约束只允许 QUEUED / RUNNING / SUCCEEDED 三种取值。
     */
    public enum State { QUEUED, ASSIGNED, RUNNING, RECONCILING, SUCCEEDED }

    /**
     * 一张订单需要依次执行的四个动作（一次取送的全过程）。
     *
     * <p>每个动作带三项属性：所属行程段 {@code leg}、中文名称 {@code label}、
     * 完成它所需要的 tick 数 {@code ticks}（内存模拟的定时器每秒 1 个 tick，相当于模拟耗时）。
     *
     * <ul>
     *   <li>{@code A1}：第一段行程 L1——从车辆当前停车点前往 A 点取货（6 tick）。</li>
     *   <li>{@code A2}：第一段行程 L1——在 A 点装货（4 tick）。</li>
     *   <li>{@code A3}：第二段行程 L2——从 A 点前往 B 点送货（8 tick）。</li>
     *   <li>{@code A4}：第二段行程 L2——在 B 点卸货（4 tick），完成后任务结束。</li>
     * </ul>
     *
     * <p>注意：枚举的声明顺序（ordinal 值 0、1、2、3）同时被当作“第几步动作”使用：
     * {@code VirtualRobot.start()} 校验命令的动作序号与设备已完成步数一致，
     * 持久化模式用 {@code completed >= 2} 表示“已完成 A1、A2，应当载货”，
     * MQTT 会话核对也用 {@code ordinal() < 2} 判断车辆应在 A 点还是 B 点。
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
     * 一条下发给设备侧的动作命令。
     *
     * <p>用 record 定义，相等性按所有字段逐一比较：调度端正是通过比较
     * “设备返回的命令是否等于订单当前未确认的命令”来判断该动作是否完成，设备也按它做幂等去重。
     *
     * @param id     命令号：内存模拟中为 {@code C001} 这类递增编号，持久化模式中为 UUID 字符串；
     *               同一动作重传时必须复用同一个命令号，设备据此识别重复下发并幂等处理
     * @param task   命令所属的订单号
     * @param action 本命令要求设备执行的动作
     */
    public record Command(String id, String task, Action action) {}

    /** 订单号：内存模拟中为 T001 这类三位序号（reset 后从 T001 重新开始）；持久化模式中为数据库 task_id（UUID）。 */
    public final String id;
    /** 当前状态（私有，通过 {@link #state()} 读取、通过本类方法迁移），新订单从 {@code QUEUED} 开始。 */
    private State state = State.QUEUED;
    /**
     * robot：已分配车辆的编号（如 R001），未分配时为 null；
     * assignment：分配号（内存模拟为 D001；持久化模式为 UUID），每发生一次“订单-车辆”分配生成一个，未分配时为 null；
     * reason：当前等待或异常的原因文本（如“两车均忙”“失联，保留绑定和进度”“快照冲突 · 请重新核对”），空串表示没有原因。
     */
    private String robot, assignment, reason = "";
    /** 已确认完成的动作数（0~4）。它既是进度，也是 {@link #next()} 取下一个动作的下标。 */
    private int completed;
    /** 已下发但尚未确认完成的命令（在途命令）；null 表示当前没有待确认的命令（下一个动作还没开始）。 */
    private Command current;

    /** @param id 订单号，如 T001 或持久化任务 UUID */
    public Order(String id) { this.id = id; }

    /**
     * 从已锁定的持久化记录还原在途动作，不下发命令或推断设备已完成。
     *
     * <p>持久化模式（{@code DispatchService.complete}）在收到设备或手动确认时调用：按数据库已确认的
     * 任务号、车辆、分配号、已完成步数 steps 和当前命令号 commandId 重建一个处于 RUNNING 状态的
     * Order（先 {@link #assign(String, String)} 再 {@link #begin(String)}），再用
     * {@link #acknowledge(Command)} 消费这次回报。还原过程不接触数据库也不调用设备。
     *
     * @param id          任务号
     * @param robot       已分配车辆编号
     * @param assignment  分配号
     * @param steps       数据库记录的已完成动作数，必须在 0~3 之间（还有动作未完成）
     * @param commandId   当前待确认的命令号，不能为空白
     * @return 还原出的 RUNNING 状态订单
     * @throws IllegalArgumentException 进度或命令号无效
     */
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

    /** @return 当前状态（只读访问器） */
    public State state() { return state; }
    /** @return 已分配车辆编号；未分配时为 null */
    public String robot() { return robot; }
    /** @return 分配号；未分配时为 null */
    public String assignment() { return assignment; }
    /** @return 当前等待或异常原因文本；空串表示无原因 */
    public String reason() { return reason; }
    /** @return 已确认完成的动作数（0~4） */
    public int completed() { return completed; }
    /** @return 已下发但未确认的命令；null 表示没有在途命令 */
    public Command current() { return current; }

    /**
     * 登记排队任务的等待原因（等待派车时调用），只允许对 QUEUED 状态的任务使用，状态不变。
     *
     * @param reason 新的原因文本
     * @throws IllegalStateException 任务已分配或已开始（不是 QUEUED）
     */
    public void waitForRobot(String reason) {
        if (state != State.QUEUED) throw new IllegalStateException("只有排队任务可以等待派车");
        this.reason = reason;
    }

    /**
     * 把排队任务分配给指定车辆：QUEUED → ASSIGNED，记下车辆号与分配号并清空等待原因。
     * 只允许从 QUEUED 迁移，同一任务不能二次分配。
     *
     * @param robot      车辆编号，不能为空白
     * @param assignment 本次分配的分配号，不能为空白
     * @throws IllegalStateException 任务已经分配过
     * @throws IllegalArgumentException 车辆号或分配号为空
     */
    public void assign(String robot, String assignment) {
        if (state != State.QUEUED) throw new IllegalStateException("任务已经分配");
        if (robot == null || robot.isBlank() || assignment == null || assignment.isBlank())
            throw new IllegalArgumentException("车辆号和分配号不能为空");
        this.robot = robot;
        this.assignment = assignment;
        reason = "";
        state = State.ASSIGNED;
    }

    /**
     * 为下一个动作（{@link #next()}）登记在途命令并进入 RUNNING 状态。
     *
     * <p>调用时机：任务分配后开始第一个动作（从 ASSIGNED 进入），或上一个动作确认后下发下一个动作
     * （从 RUNNING 进入）。要求当前没有待确认命令（{@code current == null}），即同一时刻最多一条在途命令。
     *
     * @param commandId 命令号（内存模拟为 C001 递增；持久化模式为 UUID）
     * @return 新生成并登记的命令
     * @throws IllegalStateException 状态不是 ASSIGNED/RUNNING，或已有待确认命令
     */
    public Command begin(String commandId) {
        if ((state != State.ASSIGNED && state != State.RUNNING) || current != null)
            throw new IllegalStateException("当前不能开始新动作");
        current = new Command(commandId, id, next());
        state = State.RUNNING;
        return current;
    }

    /**
     * 只消费当前命令的一次成功回报。核对期间保留原命令和进度。
     *
     * <p>判定规则：订单必须是 RUNNING、存在待确认命令，且 {@code result} 与 {@code current} 完全相等
     * （命令号、任务号、动作都相同），否则返回 false 且不做任何修改——重复、过期或乱序的回报不推进任务。
     * 消费成功时已完成动作数加一、清空 {@code current}（下一动作待下发）；
     * 如果刚完成的是最后一个动作 A4，状态进入终态 SUCCEEDED。
     *
     * @param result 回报的命令
     * @return true 表示本次回报被采纳并推进了进度；false 表示不是当前命令、未产生变化
     */
    public boolean acknowledge(Command result) {
        if (state != State.RUNNING || current == null || !current.equals(result)) return false;
        completed++;
        current = null;
        if (result.action() == Action.A4) state = State.SUCCEEDED;
        return true;
    }

    /**
     * 比对同一设备快照的任务、动作进度、载荷及在途命令。
     *
     * <p>只对活跃任务（RUNNING 或 RECONCILING）有效。核对四项：任务号一致、已完成动作数一致、
     * 载货状态符合进度约定（{@code completed >= 2} 即已完成 A1、A2 时应为载货，否则应空载）、
     * 当前在途命令一致（双方都为 null 也算一致）。全部一致 → 清空原因、状态恢复 RUNNING、返回 true；
     * 任何一项不一致 → 调用 {@link #freeze(String)} 冻结为 RECONCILING 并返回 false（不改进度、不清命令）。
     *
     * @param task    设备报告的任务号
     * @param steps   设备报告的已完成动作数
     * @param loaded  设备报告的载货状态
     * @param running 设备报告的当前执行命令（可为 null）
     * @return true 表示核对一致并恢复 RUNNING；false 表示存在冲突、已冻结为 RECONCILING
     */
    public boolean reconcile(String task, int steps, boolean loaded, Command running) {
        requireActive();
        if (!id.equals(task) || completed != steps || loaded != (completed >= 2)
                || !Objects.equals(current, running)) {
            freeze("快照冲突 · 请重新核对");
            return false;
        }
        reason = "";
        state = State.RUNNING;
        return true;
    }

    /**
     * 冻结任务：把活跃任务（RUNNING 或 RECONCILING）置为 RECONCILING 并记录原因，
     * 保持车辆绑定、已完成进度和在途命令不变，等待后续核对。非活跃任务调用抛 IllegalStateException。
     *
     * @param reason 冻结原因文本（如“失联，保留绑定和进度”“快照冲突 · 请重新核对”）
     */
    public void freeze(String reason) {
        requireActive();
        this.reason = reason;
        state = State.RECONCILING;
    }

    /** 核对与冻结的前置校验：只有仍在执行中（RUNNING）或核对中（RECONCILING）的任务才允许操作。 */
    private void requireActive() {
        if (state != State.RUNNING && state != State.RECONCILING)
            throw new IllegalStateException("任务尚未执行或已经结束");
    }
}
