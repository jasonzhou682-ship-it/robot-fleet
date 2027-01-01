package dev.robotfleet.dispatch.application;

import dev.robotfleet.dispatch.persistence.DispatchMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
@Profile("mysql")
@ConditionalOnProperty(name = "fleet.auto", matchIfMissing = true)
class QueueWorker {
    private final DispatchMapper db;
    private final DispatchService service;

    QueueWorker(DispatchMapper db, DispatchService service) {
        this.db = db;
        this.service = service;
    }

    // 每轮限量，没车立即结束。下一轮从最早仍在排队的任务继续。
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
