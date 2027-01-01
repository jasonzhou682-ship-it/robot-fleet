package dev.robotfleet.review.application;

import dev.robotfleet.delivery.persistence.DeliveryMapper;
import dev.robotfleet.dispatch.application.DispatchService;
import dev.robotfleet.dispatch.persistence.DispatchMapper;
import dev.robotfleet.review.persistence.ReviewMapper;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Profile;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

import static org.springframework.http.HttpStatus.*;

@Service
@Profile("mysql & mqtt")
public class ReviewService {
    public record Request(UUID commandId, UUID sessionId, int attempts, String operator, String reason) {}
    public record Retry(DeliveryMapper.Message message, long expiresAt) {}

    private final DispatchMapper db;
    private final ReviewMapper reviews;
    private final DispatchService service;
    private final ApplicationEventPublisher publisher;

    public ReviewService(DispatchMapper db, ReviewMapper reviews, DispatchService service, ApplicationEventPublisher publisher) {
        this.db = db;
        this.reviews = reviews;
        this.service = service;
        this.publisher = publisher;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void retry(UUID id, Request request) {
        if (request.commandId() == null || request.sessionId() == null || request.attempts() < 4
                || request.operator() == null || request.operator().isBlank() || request.operator().length() > 40
                || request.reason() == null || request.reason().isBlank() || request.reason().length() > 240)
            throw new ResponseStatusException(BAD_REQUEST, "请填写操作人、核对原因和命令信息");
        var task = db.lockTask(id.toString());
        if (task == null) throw new ResponseStatusException(NOT_FOUND);
        var binding = db.binding(task.taskId());
        if (binding == null || !request.commandId().toString().equals(task.currentCommand()))
            throw new ResponseStatusException(CONFLICT, "任务已变化");
        db.lockRobot(binding.robotId());
        var proof = reviews.evidence(task.taskId(), service.gateway());
        if (proof == null || !proof.eligible() || proof.attempts() != request.attempts()
                || !request.sessionId().toString().equals(proof.sessionId()) || reviews.claim(proof) != 1)
            throw new ResponseStatusException(CONFLICT, "设备证据不足或该次补发已处理");
        if (reviews.audit(task, proof, request.operator().strip(), request.reason().strip()) != 1)
            throw new IllegalStateException("核对记录写入失败");
        // 不改变订单状态、绑定或命令号。提交后才可发送，结果仍走原有收件箱。
        publisher.publishEvent(new Retry(reviews.message(proof), System.currentTimeMillis() + 3000));
    }
}
