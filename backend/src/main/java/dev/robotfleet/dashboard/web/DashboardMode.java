package dev.robotfleet.dashboard.web;

import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 运行模式查询接口。
 *
 * <p>{@code GET /api/v1/dashboard-mode} 告诉前端当前后端处于哪种模式，前端据此决定
 * 显示 V1 持久化调度台还是 V0 内存演示，以及是否提供“手动模拟确认”按钮：
 * <ul>
 *   <li>{@code memory}：未激活 mysql profile，只有 V0 内存模拟。</li>
 *   <li>{@code mysql}：数据库持久化派单，但由人工调用模拟确认接口逐步推进。</li>
 *   <li>{@code mqtt}：数据库持久化派单 + MQTT 设备回报，不能手动确认。</li>
 * </ul>
 * 本接口在所有运行模式下都可用。
 */
@RestController
public class DashboardMode {
    /** Spring 环境对象，用来检查当前激活的 profile。 */
    private final Environment environment;

    public DashboardMode(Environment environment) { this.environment = environment; }

    /**
     * {@code GET /api/v1/dashboard-mode}：返回运行模式名。
     * 没有激活 {@code mysql} profile 时固定为 "memory"；激活了则视是否同时激活 {@code mqtt} 返回 "mqtt" 或 "mysql"。
     */
    @GetMapping("/api/v1/dashboard-mode")
    public String mode() {
        if (!environment.matchesProfiles("mysql")) return "memory";
        return environment.matchesProfiles("mqtt") ? "mqtt" : "mysql";
    }
}
