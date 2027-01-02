package dev.robotfleet.review.web;

import dev.robotfleet.review.application.ReviewService;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

import static org.springframework.http.HttpStatus.ACCEPTED;

/**
 * 人工复核补发的 REST 接口（仅 {@code mysql & mqtt} 同时激活时注册），前缀 {@code /api/v1/dispatch/tasks}。
 * 只暴露一个“批准重发”入口，全部逻辑委托给 {@link ReviewService}。
 */
@RestController
@Profile("mysql & mqtt")
@RequestMapping("/api/v1/dispatch/tasks")
public class ReviewApi {
    /** 复核补发服务。 */
    private final ReviewService service;

    public ReviewApi(ReviewService service) { this.service = service; }

    /**
     * {@code POST /api/v1/dispatch/tasks/{id}/retry}：对指定任务的人工补发申请进行核对并批准一次重发。
     * 成功受理返回 202 Accepted（无响应体；消息由 {@code MqttGateway.onManualRetry} 在事务提交后的监听器里同步发布）；
     * 输入不合法 400，任务不存在 404，任务已变化或设备证据不足/该次补发已处理 409。
     */
    @PostMapping("/{id}/retry")
    @ResponseStatus(ACCEPTED)
    public void retry(@PathVariable UUID id, @RequestBody ReviewService.Request request) {
        service.retry(id, request);
    }
}
