package dev.robotfleet.dashboard.web;

import dev.robotfleet.dashboard.application.DashboardService;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@Profile("mysql")
@RequestMapping("/api/v1/dispatch")
public class DashboardApi {
    private final DashboardService service;

    public DashboardApi(DashboardService service) { this.service = service; }

    @GetMapping("/dashboard")
    public DashboardService.Snapshot snapshot(@RequestParam(defaultValue="ALL") DashboardService.Filter filter,
                                              @RequestParam(defaultValue="1") int page,
                                              @RequestParam(required=false) UUID task) {
        return service.snapshot(filter, page, task);
    }
}
