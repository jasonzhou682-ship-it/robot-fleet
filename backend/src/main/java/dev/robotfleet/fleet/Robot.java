package dev.robotfleet.fleet;

import dev.robotfleet.adapter.virtual.VirtualRobot;
import dev.robotfleet.task.Order;

/**
 * 内存模拟场景（V0）中的一台车，是调度端对车辆的整体视图。
 *
 * <p>只在内存模拟中使用：{@code Simulation} 维护一个包含两台 {@code Robot} 的 {@code fleet}；
 * MySQL 持久化模式不使用本类，车辆状态存于数据库的 {@code robot} 表，由 {@code DispatchMapper.Vehicle} 表示。
 *
 * <p>一台车由两部分组成：调度端的登记信息（id、电量、是否在线、是否设置了故障注入、
 * 当前绑定的订单）和设备侧的模拟器 {@link VirtualRobot}（设备自己记录的任务、位置、载货、
 * 已完成步数和正在执行的命令）。
 *
 * <p>绑定关系由 {@code bound} 字段维护：同一时刻一辆车最多绑定一张订单，一张订单最多绑定一辆车。
 * 只有任务成功完成（A4 卸货确认）时才会清空绑定；车辆失联或核对失败时绑定会保留。
 */
public final class Robot {
    /** 车辆编号（R001、R002），同时也是“编号优先”策略比较的依据。 */
    public final String id;
    /** 电量数值。只用于界面展示和高电量优先策略的选车比较，模拟期间不会消耗。 */
    public final int battery;
    /** 设备侧模拟器，保存设备自己看到的进度，与调度端状态可能因断联而不一致。 */
    public final VirtualRobot device;
    /**
     * online：调度端认为该车是否在线；false 时不会被选车（{@link #available()} 为 false），
     * 定时器也不会推进它的任务。
     * cutAfterLoad：“装货后断联”故障注入开关（默认 false）。置为 true 后，该车下一次完成
     * A2 装货确认时，{@code Simulation.tick()} 会先把它清零再调用 disconnect() 模拟失联，
     * 只触发一次且不影响后续 A3、A4。由车辆控制操作 arm/disarm 打开或关闭，手动 offline 不会清掉它；
     * 该值也随车辆视图展示给前端。
     */
    public boolean online = true, cutAfterLoad;
    /** 当前绑定的订单；null 表示该车没有任务（空闲）。 */
    public Order bound;

    /**
     * @param id      车辆编号
     * @param battery 电量（展示与选车比较用）
     * @param parking 车辆初始停车点，作为设备侧模拟器的初始位置（如 P1、P2）
     */
    public Robot(String id, int battery, String parking) {
        this.id = id;
        this.battery = battery;
        device = new VirtualRobot(parking);
    }

    /**
     * 判断该车当前能否被分配新任务（选车资格）。
     *
     * <p>必须同时满足五个条件：调度端认为在线、没有绑定订单、设备侧报告当前未载货、
     * 设备侧没有正在执行的命令、设备侧没有残留的任务号。
     * 后面三条读的是设备侧的真实状态，用来防止“调度端已释放但设备仍是脏状态”的车被重新派单。
     *
     * @return true 表示可立即分配；注意该方法只做判断，不修改任何状态
     */
    public boolean available() {
        var report = device.read();
        return online && bound == null && !report.loaded() && report.running() == null && report.task() == null;
    }

    /**
     * 生成该车“为什么不可用”的简短描述片段，供 {@code Dispatcher.waiting()} 汇总后展示给用户。
     * 例如 {@code R001 占用 T001}、{@code R002 离线}、{@code R002 离线 占用 T002}；
     * 各片段直接相连，没有分隔符。对可用的车调用只会返回车辆编号本身。
     *
     * @return 车辆编号加上离线、占用两项补充说明
     */
    public String exclusion() {
        return id + (online ? "" : " 离线") + (bound == null ? "" : " 占用 " + bound.id);
    }
}
