package dev.robotfleet;

import dev.robotfleet.execution.Simulation;
import dev.robotfleet.execution.Simulation.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static dev.robotfleet.task.Order.State.*;

class SimulationTest {
    final Simulation sim = new Simulation();
    Input input(String op, String robot) {
        Snapshot s = sim.snapshot();
        return new Input(s.run(), s.version(), UUID.randomUUID(), op, robot);
    }
    Snapshot act(String op) { return sim.apply(input(op, "R001")); }
    Ticket task(int i) { return sim.snapshot().tasks().get(i); }
    void advance(int n) { for (int i=0; i<n; i++) sim.tick(); }
    long count(String task, String type) {
        return sim.snapshot().events().stream().filter(e -> task.equals(e.task()) && type.equals(e.type())).count();
    }
    void three() { act("create"); act("create"); act("create"); }

    @Test void unloadRequired() {
        act("create");
        advance(20);
        assertEquals(3, task(0).completed());
        assertTrue(sim.snapshot().robots().getFirst().report().loaded());
        advance(4);
        assertEquals(RUNNING, task(0).state());
        advance(1);
        assertEquals(SUCCEEDED, task(0).state());
        assertEquals(4, count("T001","ACK"));
    }

    @Test void stableQueue() {
        three();
        assertEquals("R001", task(0).robot());
        assertEquals("R002", task(1).robot());
        assertTrue(task(2).reason().contains("两车均忙"));
        assertNull(task(2).current());
        assertEquals(0, count("T003","START"));
        advance(25);
        assertEquals("R001", task(2).robot());
        advance(40);
        for (Ticket t : sim.snapshot().tasks()) {
            assertEquals(1, count(t.id(),"ASSIGN"));
            assertEquals(1, count(t.id(),"DONE"));
        }
    }

    @Test void idleOfflineAndPaused() {
        act("offline"); act("create"); act("pause"); act("create");
        advance(30);
        assertEquals(SUCCEEDED,task(0).state());
        assertEquals("R002", task(0).robot());
        assertEquals(QUEUED,task(1).state());
        act("resume");
        assertEquals("R002",task(1).robot());
    }

    @Test void conflictAndRecovery() {
        act("arm"); three(); advance(26);
        assertEquals(RECONCILING, task(0).state());
        assertEquals(2, task(0).completed());
        assertEquals("R002",task(2).robot());
        act("conflict"); advance(30);
        assertEquals(RECONCILING, task(0).state());
        assertEquals("T001",sim.snapshot().robots().getFirst().task());
        assertEquals(2,count("T001","START"));
        assertEquals(SUCCEEDED,task(2).state());
        act("online"); advance(25);
        assertEquals(4,count("T001","START"));
        assertEquals(1,count("T001","DONE"));
    }

    @Test void resumeInFlight() {
        act("create"); advance(15);
        var delivery = task(0).current();
        assertEquals("A3",delivery.action().name());
        act("offline"); advance(35); act("online");
        assertEquals(delivery,task(0).current());
        advance(20);
        assertEquals(4,count("T001","START"));
        assertEquals(SUCCEEDED,task(0).state());
    }

    @Test void resetAndRetry() {
        var first = input("create",null);
        sim.apply(first); sim.apply(first);
        assertEquals(1,sim.snapshot().tasks().size());
        Snapshot clean = act("reset");
        assertTrue(clean.tasks().isEmpty());
        assertNotEquals(first.run(),clean.run());
        assertThrows(ResponseStatusException.class,()->sim.apply(first));
    }

    @Test void concurrentWrites() throws Exception {
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var jobs = new ArrayList<Future<?>>();
            for (int i=0;i<12;i++) jobs.add(pool.submit(()->{
                for (int attempt=0;attempt<30;attempt++) {
                    try { act("create"); return; }
                    catch (ResponseStatusException ex) { assertEquals(409,ex.getStatusCode().value()); }
                }
                fail("版本冲突重试耗尽");
            }));
            for (var job : jobs) job.get();
        }
        assertEquals(12,sim.snapshot().tasks().size());
        assertEquals(2,sim.snapshot().tasks().stream().filter(t->t.state()==RUNNING).count());
        advance(155);
        for (Ticket t : sim.snapshot().tasks()) {
            assertEquals(1,count(t.id(),"ASSIGN"));
            assertEquals(1,count(t.id(),"DONE"));
        }
    }
}