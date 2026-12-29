package dev.robotfleet.execution;

import dev.robotfleet.adapter.VirtualRobot.Report;
import dev.robotfleet.dispatch.Dispatcher;
import dev.robotfleet.fleet.Robot;
import dev.robotfleet.task.Order;
import dev.robotfleet.task.Order.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import java.time.Instant;
import java.util.*;
import static org.springframework.http.HttpStatus.*;
import static dev.robotfleet.task.Order.State.*;

@Service
public class Simulation {
    public record Event(int seq, Instant time, String task, String robot, String assignment,
                        String leg, Action action, String command, String type, String message) {}
    public record Vehicle(String id, int battery, boolean online, boolean cutAfterLoad, String task,
                          String occupancy, String motion, Report report) {}
    public record Ticket(String id, State state, String robot, String assignment, String reason,
                         int completed, Command current) {}
    public record Snapshot(UUID run, int version, boolean paused, List<Vehicle> robots,
                           List<Ticket> tasks, List<Event> events) {}
    public record Input(UUID run, int version, UUID requestId, String operation, String robot) {}
    private final Dispatcher dispatcher = new Dispatcher();
    private final List<Order> queue = new ArrayList<>();
    private final List<Event> events = new ArrayList<>();
    private final Map<UUID, Input> requests = new HashMap<>();
    private List<Robot> fleet;
    private boolean paused;
    private UUID run;
    private int commands, assignments;

    public Simulation() { reset(); }

    private void reset() {
        run = UUID.randomUUID();
        fleet = List.of(new Robot("R001", 40, "P1"), new Robot("R002", 80, "P2"));
        queue.clear();
        requests.clear();
        events.clear();
        paused = false;
        commands = assignments = 0;
        recordEvent(null, null, null, "RESET", "模拟场景就绪");
    }

    private void recordEvent(Order o, Robot r, Command c, String type, String message) {
        events.add(new Event(events.size()+1, Instant.now(), o == null ? null : o.id,
            r == null ? null : r.id, o == null ? null : o.assignment,
            c == null ? null : c.action().leg, c == null ? null : c.action(),
            c == null ? null : c.id(), type, message));
    }

    // HTTP 写入、定时器和快照共用同一把锁。版本只在业务事件发生时推进。
    public synchronized Snapshot apply(Input in) {
        if (in.requestId() == null || in.operation() == null) throw new ResponseStatusException(BAD_REQUEST);
        Input previous = requests.get(in.requestId());
        if (in.equals(previous)) return snapshot();
        if (previous != null || !run.equals(in.run()) || events.size() != in.version())
            throw new ResponseStatusException(CONFLICT);
        switch (in.operation()) {
            case "create" -> {
                Order o = new Order("T%03d".formatted(queue.size()+1));
                queue.add(o);
                recordEvent(o, null, null, "CREATE", "已受理 · A 取货 → B 送货");
            }
            case "reset" -> reset();
            case "pause", "resume" -> {
                paused = in.operation().equals("pause");
                recordEvent(null, null, null, "DISPATCH", paused ? "暂停新派单" : "恢复新派单");
            }
            default -> control(fleet.stream().filter(r -> r.id.equals(in.robot())).findFirst()
                .orElseThrow(() -> new ResponseStatusException(BAD_REQUEST)), in.operation());
        }
        requests.put(in.requestId(), in);
        dispatch();
        return snapshot();
    }

    private void dispatch() {
        for (Order o : queue) {
            if (o.state != QUEUED) continue;
            Robot r = paused ? null : dispatcher.choose(fleet).orElse(null);
            if (r == null) {
                String reason = paused ? "已暂停新派单" : dispatcher.waiting(fleet);
                if (!reason.equals(o.reason)) recordEvent(o, null, null, "WAIT", reason);
                o.reason = reason;
                continue;
            }
            o.state = ASSIGNED;
            o.reason = "";
            o.robot = r.id;
            o.assignment = "D%03d".formatted(++assignments);
            r.bound = o;
            recordEvent(o, r, null, "ASSIGN", "按编号优先分配给 " + r.id);
            start(r);
        }
    }

    private void start(Robot r) {
        Order o = r.bound;
        o.current = new Command("C%03d".formatted(++commands), o.id, o.next());
        r.device.start(o.current);
        o.state = RUNNING;
        recordEvent(o, r, o.current, "START", o.next().label + " · 已开始");
    }

    @Scheduled(fixedDelay = 1000)
    public synchronized void tick() {
        for (Robot r : fleet) {
            Order o = r.bound;
            if (!r.online || o == null || o.state != RUNNING) continue;
            if (o.current == null) {
                start(r);
                continue;
            }
            Command result = r.device.tick();
            if (result == null || !result.equals(o.current)) continue;
            recordEvent(o, r, result, "ACK", result.action().label + " · 成功确认");
            o.completed++;
            o.current = null;
            if (result.action() == Action.A4) {
                r.device.release();
                o.state = SUCCEEDED;
                r.bound = null;
                recordEvent(o, r, null, "DONE", "任务完成 · 释放 " + r.id);
            } else if (result.action() == Action.A2 && r.cutAfterLoad) {
                r.cutAfterLoad = false;
                disconnect(r);
            }
        }
        dispatch();
    }

    private void disconnect(Robot r) {
        r.online = false;
        Order o = r.bound;
        if (o != null) {
            o.state = RECONCILING;
            o.reason = "失联，保留绑定和进度";
        }
        recordEvent(o, r, o == null ? null : o.current, "OFFLINE", r.id + " 离线");
    }

    private void control(Robot r, String op) {
        Order o = r.bound;
        switch (op) {
            case "arm", "disarm" -> {
                r.cutAfterLoad = op.equals("arm");
                recordEvent(o, r, null, "FAULT", r.cutAfterLoad ? "下次装货后断联" : "已撤销断联计划");
            }
            case "offline" -> disconnect(r);
            case "online", "conflict" -> {
                r.online = true;
                if (o == null) {
                    recordEvent(null, r, null, "ONLINE", r.id + " 恢复在线");
                    return;
                }
                Report report = r.device.read();
                // 仅污染本次读取，下一次可以重新查询模拟车的真实载荷。
                if (op.equals("conflict")) report = new Report(report.task(), report.completed(),
                    !report.loaded(), report.running(), report.position(), report.elapsed());
                boolean loaded = o.completed >= 2;
                if (!o.id.equals(report.task()) || o.completed != report.completed() ||
                    loaded != report.loaded() || !Objects.equals(o.current, report.running())) {
                    o.state = RECONCILING;
                    o.reason = "快照冲突 · 请重新核对";
                    recordEvent(o, r, o.current, "CONFLICT", "保持绑定 · " + report);
                    return;
                }
                o.reason = "";
                o.state = RUNNING;
                recordEvent(o, r, o.current, "MATCH", "核对一致 · 已完成 " + o.completed +
                    " 步 · " + (loaded ? "载货" : "空载") +
                    (o.current == null ? " · 下一动作未开始" : " · 接续原命令"));
                if (o.current == null) start(r);
            }
            default -> throw new ResponseStatusException(BAD_REQUEST);
        }
    }

    private Vehicle view(Robot r) {
        Report p = r.device.read();
        String occupancy = r.bound == null ? "空闲" : r.bound.state == RECONCILING ? "核对中" : "已占用";
        String motion = !r.online ? "离线" : p.running() == null ? "静止" : p.running().action().label;
        return new Vehicle(r.id, r.battery, r.online, r.cutAfterLoad,
            r.bound == null ? null : r.bound.id, occupancy, motion, p);
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(run, events.size(), paused, fleet.stream().map(this::view).toList(),
            queue.stream().map(o -> new Ticket(o.id, o.state, o.robot, o.assignment,
                o.reason, o.completed, o.current)).toList(), List.copyOf(events));
    }
}