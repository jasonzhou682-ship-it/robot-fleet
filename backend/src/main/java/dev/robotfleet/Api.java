package dev.robotfleet;

import dev.robotfleet.execution.Simulation;
import dev.robotfleet.execution.Simulation.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.util.List;
import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api/v1")
public class Api {
    private final Simulation sim;
    public Api(Simulation sim) { this.sim = sim; }

    @GetMapping("/snapshot")
    Snapshot snapshot() { return sim.snapshot(); }

    @GetMapping("/robots")
    List<Vehicle> robots() { return snapshot().robots(); }

    @GetMapping("/tasks/{id}")
    Ticket task(@PathVariable String id) {
        return snapshot().tasks().stream().filter(t -> t.id().equals(id)).findFirst()
            .orElseThrow(() -> new ResponseStatusException(NOT_FOUND));
    }

    @GetMapping("/tasks/{id}/events")
    List<Event> events(@PathVariable String id) {
        return snapshot().events().stream().filter(e -> id.equals(e.task())).toList();
    }

    @PostMapping(value="/tasks", consumes="application/json")
    Snapshot create(@RequestBody Input input) {
        return sim.apply(new Input(input.run(), input.version(), input.requestId(), "create", null));
    }

    @PostMapping(value="/simulation/runs", consumes="application/json")
    Snapshot control(@RequestBody Input input) { return sim.apply(input); }
}