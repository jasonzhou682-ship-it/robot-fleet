package dev.robotfleet.dashboard.application;

import dev.robotfleet.dashboard.persistence.DashboardMapper;
import dev.robotfleet.dashboard.persistence.DashboardMapper.Counts;
import dev.robotfleet.dashboard.persistence.DashboardMapper.Cursor;
import dev.robotfleet.dashboard.persistence.DashboardMapper.Entry;
import dev.robotfleet.dashboard.persistence.DashboardMapper.Job;
import dev.robotfleet.dashboard.persistence.DashboardMapper.Robot;
import dev.robotfleet.dashboard.persistence.DashboardMapper.Step;
import dev.robotfleet.dispatch.application.DispatchService;
import dev.robotfleet.review.persistence.ReviewMapper;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * V1 调度台查询服务（仅 {@code mysql} profile）：组装页面一次性需要的只读快照。
 *
 * <p>把数据库里的任务、车辆、事件、异常历史和核对证据拼成一个 {@link Snapshot} 返回给前端；
 * 只读、不修改任何状态。游标查询 {@link #cursor()} 供 WebSocket 判断是否有变化。
 */
@Service
@Profile("mysql")
public class DashboardService {
    /** 任务列表的状态筛选条件：全部 / 排队中 / 执行中 / 已完成。 */
    public enum Filter { ALL, QUEUED, RUNNING, SUCCEEDED }
    /**
     * 调度台页面快照，是 {@code GET /api/v1/dispatch/dashboard} 的响应体。
     *
     * @param cursor   数据库变化游标（前端可据此判断数据是否有更新）
     * @param counts   三种状态的任务总数
     * @param robots   车辆状态列表
     * @param page     当前页码（已截到 1..pages）
     * @param pages    总页数（至少 1，每页 8 条任务）
     * @param tasks    当前筛选条件下的当前页任务列表
     * @param selected 当前选中的任务（指定任务不存在或未指定时取当前页第一条，可为 null）
     * @param steps    选中任务的各动作步骤及重试次数（无选中时为空列表）
     * @param events   选中任务的事件时间线（任务事件 + 异常历史合并，无选中时为空列表）
     * @param history  全车队最近 50 条异常与恢复记录
     * @param review   选中在途任务的人工核对证据（仅在选中任务为 RUNNING 且启用了 MQTT 网关时查询，否则 null）
     * @param strategy 当前选车策略名（ID / BATTERY）
     */
    public record Snapshot(Cursor cursor, Counts counts, List<Robot> robots, int page, int pages,
                           List<Job> tasks, Job selected, List<Step> steps, List<Entry> events, List<Entry> history,
                           ReviewMapper.Evidence review, String strategy) {}

    /** 调度台数据访问（车辆、任务、事件查询）。 */
    private final DashboardMapper db;
    /** 派单服务：提供当前网关标识（判断是否 MQTT 模式）与选车策略名。 */
    private final DispatchService service;
    /** 人工核对证据查询。 */
    private final ReviewMapper reviews;

    public DashboardService(DashboardMapper db, DispatchService service, ReviewMapper reviews) {
        this.db = db;
        this.service = service;
        this.reviews = reviews;
    }

    /** 查询数据库当前的变化游标（WebSocket 推送判断用）。 */
    public Cursor cursor() { return db.cursor(); }

    /** 在同一读事务中组装列表、详情与核对证据，避免跨时刻拼接状态。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Snapshot snapshot(Filter filter, int page, UUID task) {
        var counts = db.counts();
        long total = switch (filter) {
            case QUEUED -> counts.queued();
            case RUNNING -> counts.running();
            case SUCCEEDED -> counts.succeeded();
            case ALL -> counts.queued() + counts.running() + counts.succeeded();
        };
        int pages = Math.max(1, (int)Math.ceil(total / 8.0));
        int index = Math.clamp(page, 1, pages);
        var rows = db.page(filter.name(), (index - 1L) * 8);
        Job selected = task == null ? null : db.job(task.toString());
        if (selected == null && !rows.isEmpty()) selected = rows.getFirst();
        return new Snapshot(db.cursor(), counts, db.robots(service.gateway()), index, pages, rows, selected,
                selected == null ? List.of() : db.steps(selected.taskId()),
                selected == null ? List.of() : db.events(selected.taskId()), db.history(),
                selected == null || service.gateway() == null || !"RUNNING".equals(selected.status())
                        ? null : reviews.evidence(selected.taskId(), service.gateway()), service.strategy().name());
    }
}
