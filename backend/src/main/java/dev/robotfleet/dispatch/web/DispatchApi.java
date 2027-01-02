package dev.robotfleet.dispatch.web;

import dev.robotfleet.delivery.persistence.DeliveryMapper;
import dev.robotfleet.dispatch.application.DispatchService;
import dev.robotfleet.dispatch.application.DispatchService.View;
import dev.robotfleet.dispatch.model.Instruction;
import dev.robotfleet.dispatch.persistence.DispatchMapper;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * V1 持久化派单的 REST 接口层（仅 {@code mysql} profile 注册），前缀 {@code /api/v1/dispatch}。
 *
 * <p>接口很薄，全部委托给 {@link DispatchService}：查询车辆与任务、按幂等键创建任务、手动派单、
 * 以及（仅非 MQTT 模式可用的）手动模拟确认。异常由服务层抛出，Spring 转换成对应的 400/404/409。
 */
@RestController
@Profile("mysql")
@RequestMapping("/api/v1/dispatch")
public class DispatchApi {
    /** 派单服务。 */
    private final DispatchService service;

    public DispatchApi(DispatchService service) { this.service = service; }

    /** {@code GET /api/v1/dispatch/robots}：返回全部车辆的交付状态列表（占用、载荷、当前任务/命令、链路核对状态、重试次数）。 */
    @GetMapping("/robots")
    public List<DeliveryMapper.RobotStatus> robots() { return service.robots(); }

    /** {@code GET /api/v1/dispatch/tasks}：返回最近 100 张任务（按创建时间倒序）。 */
    @GetMapping("/tasks")
    public List<DispatchMapper.Task> recent() { return service.recent(); }

    /**
     * {@code POST /api/v1/dispatch/tasks}：受理一张新的取送单并返回任务详情。
     *
     * <p>请求头 {@code Idempotency-Key} 必填（UUID），作为受理幂等键：同一个键重复提交只创建一张任务，
     * 返回的仍是首次创建的任务；缺请求头由 Spring 返回 400。
     */
    @PostMapping("/tasks")
    public View create(@RequestHeader("Idempotency-Key") UUID requestId) {
        return service.create(requestId);
    }

    /** {@code GET /api/v1/dispatch/tasks/{id}}：按任务 UUID 查询详情（任务、有效分配、当前命令、事件）；不存在返回 404。 */
    @GetMapping("/tasks/{id}")
    public View get(@PathVariable UUID id) { return service.get(id.toString()); }

    /**
     * {@code POST /api/v1/dispatch/tasks/{id}/assign}：手动派单，把排队任务分配给可用车辆并开始第一个动作。
     * 任务已分配（状态不是 QUEUED）返回 409；无可用车辆时返回的任务详情中 binding 为 null（任务保持排队）。
     */
    @PostMapping("/tasks/{id}/assign")
    public View dispatch(@PathVariable UUID id) { return service.dispatch(id.toString()); }

    /**
     * {@code POST /api/v1/dispatch/simulation/confirm}：手动模拟设备确认（仅非 MQTT 模式）。
     * 请求体是任务详情里的 current 命令（Instruction）原样回传，返回推进后的任务详情；
     * 重复或过期的命令不推进但返回 200；命令与分配/车辆/动作不符返回 409；MQTT 模式调用返回 409“请等待设备回报”。
     */
    @PostMapping("/simulation/confirm")
    public View confirm(@RequestBody Instruction result) { return service.confirm(result); }
}
