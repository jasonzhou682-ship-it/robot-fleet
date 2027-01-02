package dev.robotfleet.dashboard.web;

import dev.robotfleet.dashboard.application.DashboardService;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * V1 调度台的 HTTP 查询入口（仅在 {@code mysql} profile 下注册），前缀 {@code /api/v1/dispatch}。
 *
 * <p>只有一个只读接口：前端在收到 WebSocket 的变化通知（或轮询降级）后，调用本接口一次性拿到
 * 页面所需的全部数据（统计、车辆、任务分页、选中任务详情、事件时间线、异常历史和核对证据）。
 */
@RestController
@Profile("mysql")
@RequestMapping("/api/v1/dispatch")
public class DashboardApi {
    /** 调度台查询服务，负责在同一个只读事务中组装快照。 */
    private final DashboardService service;

    public DashboardApi(DashboardService service) { this.service = service; }

    /**
     * {@code GET /api/v1/dispatch/dashboard}：返回调度台页面快照。
     *
     * @param filter 任务状态筛选，取值 ALL（默认）/ QUEUED / RUNNING / SUCCEEDED
     * @param page   页码，从 1 开始（默认 1；超出范围会被截到 1..总页数）
     * @param task   可选，要选中的任务 UUID；不传则选中当前页第一条
     * @return 调度台快照（见 {@link DashboardService.Snapshot}）
     */
    @GetMapping("/dashboard")
    public DashboardService.Snapshot snapshot(@RequestParam(defaultValue="ALL") DashboardService.Filter filter,
                                              @RequestParam(defaultValue="1") int page,
                                              @RequestParam(required=false) UUID task) {
        return service.snapshot(filter, page, task);
    }
}
