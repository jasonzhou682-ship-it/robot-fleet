package dev.robotfleet.dispatch.web;

import dev.robotfleet.delivery.persistence.DeliveryMapper;
import dev.robotfleet.dispatch.application.DispatchService.View;
import dev.robotfleet.dispatch.application.DispatchService;
import dev.robotfleet.dispatch.model.Instruction;
import dev.robotfleet.dispatch.persistence.DispatchMapper;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@Profile("mysql")
@RequestMapping("/api/v1/dispatch")
public class DispatchApi {
    private final DispatchService service;

    public DispatchApi(DispatchService service) { this.service = service; }

    @GetMapping("/robots")
    public List<DeliveryMapper.RobotStatus> robots() { return service.robots(); }

    @GetMapping("/tasks")
    public List<DispatchMapper.Task> recent() { return service.recent(); }

    @PostMapping("/tasks")
    public View create(@RequestHeader("Idempotency-Key") UUID requestId) {
        return service.create(requestId);
    }

    @GetMapping("/tasks/{id}")
    public View get(@PathVariable UUID id) { return service.get(id.toString()); }

    @PostMapping("/tasks/{id}/assign")
    public View dispatch(@PathVariable UUID id) { return service.dispatch(id.toString()); }

    @PostMapping("/simulation/confirm")
    public View confirm(@RequestBody Instruction result) { return service.confirm(result); }
}
