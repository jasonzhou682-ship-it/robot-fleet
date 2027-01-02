package dev.robotfleet.dispatch;

import dev.robotfleet.fleet.Robot;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 派单器：负责在内存车队中“选哪台车”以及“没车可派时怎么解释原因”。
 *
 * <p>选车策略由 {@link Strategy} 决定：默认编号优先（ID），可选高电量优先（BATTERY）。派单器只做选择和
 * 原因计算，不修改车辆或订单的任何状态；真正的分配绑定由 {@code Simulation.dispatch()} 完成。
 * 数据库持久化模式的候选车辆查询（{@code DispatchMapper.candidate}）使用相同的排序和同分处理，
 * 只是比较交给 SQL 完成。
 */
public class Dispatcher {
    /**
     * 选车策略。
     * <ul>
     *   <li>{@code ID}：默认策略，可用车辆中车辆编号字典序最小者优先（R001 先于 R002）。</li>
     *   <li>{@code BATTERY}：可用车辆中电量高者优先，电量相同仍按编号升序（同分处理）。</li>
     * </ul>
     * 由配置项 {@code fleet.strategy} 决定；数据库迁移 V5 为两辆模拟车设置了固定电量（R001 为 40，R002 为 80）。
     */
    public enum Strategy { ID, BATTERY }
    /** 当前选车策略，构造时确定，之后不再变化。 */
    private final Strategy strategy;

    /** 无参构造：使用默认的编号优先策略（V0 行为）。 */
    public Dispatcher() { this(Strategy.ID); }
    /** @param strategy 选车策略，不允许为 null */
    public Dispatcher(Strategy strategy) { this.strategy = Objects.requireNonNull(strategy); }
    /** @return 当前使用的选车策略（用于快照/界面展示） */
    public Strategy strategy() { return strategy; }

    /**
     * 先筛选可用车辆。默认按编号升序，高电量策略按电量降序，同分按编号升序。
     *
     * <p>具体做法：编号优先策略的比较器只看车辆编号；高电量策略先按电量降序（{@code reversed()}），
     * 电量相同再按编号升序。先过滤 {@code Robot.available()} 为 true 的车，再取排序最靠前的一台，
     * 只做选择，不修改任何状态。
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
     * <p>规则：如果所有车都已经绑定了订单，原因是“两车均忙”；否则（存在空闲但离线、载货或设备侧有残留状态的车）
     * 原因是“无可用车辆”。后面统一追加 “ · ” 和每辆车的 {@link Robot#exclusion()} 描述，
     * 用中文逗号连接。例如：{@code 两车均忙 · R001 占用 T001，R002 占用 T002}。
     *
     * <p>注意：“两车”是固定两车场景的硬编码文案，如果车队数量变化需要同步修改这里。
     *
     * @param fleet 当前全部车辆（调用前提：其中没有任何一辆车可用）
     * @return 完整的原因文本
     */
    public String waiting(List<Robot> fleet) {
        String reason = fleet.stream().allMatch(r -> r.bound != null) ? "两车均忙" : "无可用车辆";
        return reason + " · " + fleet.stream().map(Robot::exclusion).collect(Collectors.joining("，"));
    }
}
