package dev.robotfleet.dashboard.application;

import dev.robotfleet.dashboard.persistence.DashboardMapper.*;
import dev.robotfleet.dashboard.persistence.DashboardMapper;
import dev.robotfleet.dispatch.application.DispatchService;
import dev.robotfleet.review.persistence.ReviewMapper;
import org.springframework.context.annotation.Profile;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

@Service
@Profile("mysql")
public class DashboardService {
    public enum Filter { ALL, QUEUED, RUNNING, SUCCEEDED }
    public record Snapshot(Cursor cursor, Counts counts, List<Robot> robots, int page, int pages,
                           List<Job> tasks, Job selected, List<Step> steps, List<Entry> events, List<Entry> history,
                           ReviewMapper.Evidence review, String strategy) {}

    private final DashboardMapper db;
    private final DispatchService service;
    private final ReviewMapper reviews;

    public DashboardService(DashboardMapper db, DispatchService service, ReviewMapper reviews) {
        this.db = db;
        this.service = service;
        this.reviews = reviews;
    }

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
