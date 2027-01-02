package dev.robotfleet.dispatch.application;

import dev.robotfleet.dispatch.persistence.DispatchMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * 后台自动派单任务（仅 {@code mysql} profile 且配置项 {@code fleet.auto} 为 true 或未配置时启用）。
 *
 * <p>每 250 毫秒从队列里取最早的 QUEUED 任务，调用 {@link DispatchService#dispatch(String)}
 * 尝试分配给可用车辆；需要单独验证手动派单竞争时可用 {@code --fleet.auto=false} 关闭它。
 */
@Component
@Profile("mysql")
@ConditionalOnProperty(name = "fleet.auto", matchIfMissing = true)
class QueueWorker {
    /** 派单数据访问（查队首用）。 */
    private final DispatchMapper db;
    /** 派单服务（通过 Spring 代理调用，@Transactional 生效）。 */
    private final DispatchService service;

    QueueWorker(DispatchMapper db, DispatchService service) {
        this.db = db;
        this.service = service;
    }

    // 每轮限量，没车立即结束。下一轮从最早仍在排队的任务继续。
    /**
     * 自动派单的一轮：最多循环 16 次，每次取当前最早的 QUEUED 任务（按创建时间、任务号）调用派单。
     * 队列为空（head 返回 null）立即结束；派单返回的视图 binding 为 null 说明当前没有可用车辆，立即结束本轮，
     * 等下一轮（车辆释放或链路恢复后）再重试。若任务在并发下已被其他操作分配/变化（409），忽略该异常并继续下一个；
     * 其他异常（如 404）原样抛出。
     */
    @Scheduled(fixedDelay = 250)
    void drain() {
        for (int i = 0; i < 16; i++) {
            String id = db.head();
            if (id == null) return;
            try {
                if (service.dispatch(id).binding() == null) return;
            } catch (ResponseStatusException e) {
                if (e.getStatusCode().value() != 409) throw e;
            }
        }
    }
}
