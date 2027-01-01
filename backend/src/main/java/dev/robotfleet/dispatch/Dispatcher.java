package dev.robotfleet.dispatch;

import dev.robotfleet.fleet.Robot;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 派单器：负责“选哪台车”以及“没车可派时怎么解释原因”。
 *
 * <p>V0 采用最简单的“编号优先”策略（可用车辆中取编号最小的那台）。
 * 派单器只做选择和计算原因，不修改车辆或订单的任何状态，真正的分配动作由
 * {@code Simulation.dispatch()} 完成。与持久化派单使用相同的排序和同分处理。
 */
public class Dispatcher {
    public enum Strategy { ID, BATTERY }
    private final Strategy strategy;

    public Dispatcher() { this(Strategy.ID); }
    public Dispatcher(Strategy strategy) { this.strategy = Objects.requireNonNull(strategy); }
    public Strategy strategy() { return strategy; }

    /**
     * 先筛选可用车辆。默认按编号升序，高电量策略按电量降序，同分按编号升序。
     *
     * @param fleet 当前全部车辆
     * @return 选中的车辆；没有可用车辆时返回 {@link Optional#empty()}
     */
    public Optional<Robot> choose(List<Robot> fleet) {
        Comparator<Robot> byId = Comparator.comparing(r -> r.id);
        Comparator<Robot> order = strategy == Strategy.BATTERY
                ? Comparator.comparingInt((Robot r) -> r.battery).reversed().thenComparing(byId) : byId;
        return fleet.stream().filter(Robot::available).min(order);
    }

    /**
     * 在没有可用车辆时，生成一段面向用户的等待原因文本。
     *
     * <p>规则：如果所有车都已经绑定了订单，原因是“两车均忙”；否则（存在空闲但离线、
     * 载货或设备侧有残留状态的车）原因是“无可用车辆”。后面统一追加 “ · ”
     * 和每辆车的 {@link Robot#exclusion()} 描述，用中文逗号连接。
     * 例如：{@code 两车均忙 · R001 占用 T001，R002 占用 T002}。
     *
     * <p>注意：“两车”是 V0 固定两车场景的硬编码文案，如果车队数量变化需要同步修改这里。
     *
     * @param fleet 当前全部车辆（调用前提：其中没有任何一辆车可用）
     * @return 完整的原因文本
     */
    public String waiting(List<Robot> fleet) {
        String reason = fleet.stream().allMatch(r -> r.bound != null) ? "两车均忙" : "无可用车辆";
        return reason + " · " + fleet.stream().map(Robot::exclusion).collect(Collectors.joining("，"));
    }
}
