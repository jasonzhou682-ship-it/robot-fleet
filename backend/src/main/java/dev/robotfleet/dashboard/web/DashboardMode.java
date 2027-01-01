package dev.robotfleet.dashboard.web;

import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class DashboardMode {
    private final Environment environment;

    public DashboardMode(Environment environment) { this.environment = environment; }

    @GetMapping("/api/v1/dashboard-mode")
    public String mode() {
        if (!environment.matchesProfiles("mysql")) return "memory";
        return environment.matchesProfiles("mqtt") ? "mqtt" : "mysql";
    }
}
