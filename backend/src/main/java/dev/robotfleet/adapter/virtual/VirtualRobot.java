package dev.robotfleet.adapter.virtual;

import dev.robotfleet.task.Order.Command;

import java.util.HashMap;
import java.util.Map;

// 模拟端只保存自身所见的进度，不读取调度端订单对象。
/**
 * 模拟设备端的一台车（V0 用纯内存对象代替真实机器人）。
 *
 * <p>设计要点：设备侧不读取也不依赖调度端的 {@code Order} 对象，只通过
 * {@link #start(Command)} 接收命令、通过 {@link #read()} 和 {@link #tick()} 对外报告结果。
 * 设备只记录“自己看到的”进度：当前或最后执行的任务号、当前位置、是否载货、
 * 已完成动作数、正在执行的命令以及该命令已消耗的 tick 数。
 * 正因为设备状态和调度端状态各存一份，才可能出现“断联后重新核对”的场景。
 */
public final class VirtualRobot {
    /**
     * 设备状态的一次性只读快照，用来向调度端汇报（也出现在车辆视图里）。
     *
     * @param task      设备当前或最后承载的任务号；空闲时为 null
     * @param completed 设备侧已完成的动作数（0~4）
     * @param loaded    当前是否载着货（A2 装货后为 true，A4 卸货后为 false）
     * @param running   正在执行的命令；设备静止时为 null
     * @param position  当前位置：初始为停车点（P1/P2），A1 完成后变为 A，A3 完成后变为 B
     * @param elapsed   正在执行的命令已经消耗的 tick 数
     */
    public record Report(String task, int completed, boolean loaded, Command running, String position, int elapsed) {}
    /**
     * task：设备当前或最后承载的任务号；position：设备当前位置，
     * 初始为停车点（P1/P2），A1 完成后变为 A，A3 完成后变为 B，任务释放后仍保留。
     */
    // 场景重置时随设备一起清空，释放车辆后仍能识别迟到的重发。
    private final Map<String, Command> finished = new HashMap<>();
    public enum Receipt { STARTED, RUNNING, COMPLETED }

    private String task, position;
    /** 设备是否载货。 */
    private boolean loaded;
    /** completed：设备侧已完成的动作数；elapsed：正在执行的命令已经消耗的 tick 数。 */
    private int completed, elapsed;
    /** 正在执行的命令；null 表示设备静止。 */
    private Command running;

    /** @param parking 初始停车点，作为设备的初始位置 */
    public VirtualRobot(String parking) { position = parking; }

    /**
     * 读取设备当前状态快照。
     * @return 不可变 Report，后续设备状态变化不会影响已取出的报告
     */
    public Report read() { return new Report(task, completed, loaded, running, position, elapsed); }

    /**
     * 接收并开始执行一条动作命令。
     *
     * <p>同号同内容返回执行中或已完成，不重置计时。同号不同内容直接拒绝。
     *
     * <p>以下情况视为非法下发，抛出 {@link IllegalStateException}：
     * 设备正在执行另一条命令；命令的动作序号不等于设备已完成的动作数（不是紧接着的下一个动作，跳步或重复）；
     * 设备上残留的是另一个任务号的未释放任务。
     *
     * <p>校验通过后记录任务号、把命令置为执行中，并把已消耗 tick 数清零。
     * 注意这里只是登记命令，真正推进进度靠后续的 {@link #tick()}。
     *
     * @param command 要执行的命令
     */
    public Receipt start(Command command) {
        Command previous = finished.get(command.id());
        if (previous != null) {
            if (!previous.equals(command)) throw new IllegalStateException("已完成命令号内容冲突");
            return Receipt.COMPLETED;
        }
        if (command.equals(running)) return Receipt.RUNNING;
        if (running != null || command.action().ordinal() != completed ||
                (task != null && !task.equals(command.task()))) throw new IllegalStateException();
        task = command.task();
        running = command;
        elapsed = 0;
        return Receipt.STARTED;
    }

    /**
     * 将设备当前命令推进一步，每调用一次消耗 1 个 tick。
     *
     * <p>设备静止（没有执行中的命令）时返回 null；命令耗时未达到 {@code action.ticks} 时
     * 也只把已消耗 tick 加一然后返回 null。
     *
     * <p>达到所需 tick 数后，根据动作更新设备对“世界”的认知：
     * A1 → 到达 A 点（position 设为 "A"）；A2 → 装载货物（loaded=true）；
     * A3 → 到达 B 点（position 设为 "B"）；A4 → 卸下货物（loaded=false）。
     * 然后返回这条已完成的命令，把执行中命令清空、tick 计数清零、已完成动作数加一。
     *
     * <p>完成后设备处于静止状态，下一个动作需要等调度端确认后再调用 {@link #start(Command)} 下发。
     *
     * @return 刚好在本 tick 完成的命令；仍在执行中或静止时返回 null
     */
    public Command tick() {
        if (running == null || ++elapsed < running.action().ticks) return null;
        switch (running.action()) {
            case A1 -> position = "A";
            case A2 -> loaded = true;
            case A3 -> position = "B";
            case A4 -> loaded = false;
        }
        Command result = running;
        finished.put(result.id(), result);
        running = null;
        elapsed = 0;
        completed++;
        return result;
    }

    /**
     * 任务成功结束后清理设备上的任务信息，让设备可以接受下一单。
     *
     * <p>只有 4 个动作全部完成且当前未载货时才允许释放（对应“必须确认卸货成功才算完成”），
     * 否则抛出 {@link IllegalStateException}。
     *
     * <p>释放时清空任务号、已完成动作数归零；位置保留在最后到达的地点（B 点），
     * 下一单的 A1 会从这里出发。电量不由设备管理。
     */
    public void release() {
        if (completed != 4 || loaded) throw new IllegalStateException();
        task = null;
        completed = 0;
    }
}
