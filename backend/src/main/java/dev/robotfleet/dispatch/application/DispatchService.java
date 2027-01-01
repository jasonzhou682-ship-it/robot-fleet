package dev.robotfleet.dispatch.application;

import dev.robotfleet.delivery.persistence.DeliveryMapper;
import dev.robotfleet.dispatch.Dispatcher.Strategy;
import dev.robotfleet.dispatch.model.Instruction;
import dev.robotfleet.dispatch.persistence.DispatchMapper.*;
import dev.robotfleet.dispatch.persistence.DispatchMapper;
import dev.robotfleet.task.Order;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

import static dev.robotfleet.task.Order.State.*;
import static org.springframework.http.HttpStatus.*;

@Service
@Profile("mysql")
@Transactional(isolation = Isolation.READ_COMMITTED)
public class DispatchService {
    public record View(Task task, Binding binding, Instruction current, List<Event> events) {}
    private final DispatchMapper db;
    private final DeliveryMapper delivery;
    private final String gateway;
    private final String transport;
    private final Strategy strategy;

    public DispatchService(DispatchMapper db, DeliveryMapper delivery, Environment environment) {
        this.db = db;
        this.delivery = delivery;
        strategy = environment.getProperty("fleet.strategy", Strategy.class, Strategy.ID);
        gateway = environment.matchesProfiles("mqtt") ? id() : null;
        transport = gateway == null ? "MANUAL" : "MQTT";
    }

    @Transactional(readOnly = true)
    public List<DeliveryMapper.RobotStatus> robots() { return delivery.robots(gateway); }

    public String gateway() { return gateway; }
    public Strategy strategy() { return strategy; }

    private static String id() { return UUID.randomUUID().toString(); }

    private static void requireOne(int rows) {
        if (rows != 1) throw new ResponseStatusException(CONFLICT, "派单记录已变化");
    }

    private static Task existing(Task task) {
        if (task == null) throw new ResponseStatusException(NOT_FOUND, "任务不存在");
        return task;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public View get(String taskId) {
        Task task = existing(db.find(taskId));
        Instruction current = task.currentCommand() == null ? null : db.pending(task.currentCommand());
        return new View(task, db.binding(taskId), current, db.events(taskId));
    }

    @Transactional(readOnly = true)
    public List<Task> recent() { return db.recent(); }

    public View create(UUID requestId) {
        if (requestId == null) throw new ResponseStatusException(BAD_REQUEST, "缺少请求号");
        String candidate = id();
        db.create(candidate, requestId.toString());
        String taskId = db.byRequest(requestId.toString());
        if (candidate.equals(taskId)) requireOne(db.event(taskId, 0, "CREATE", null, null));
        return get(taskId);
    }

    // 所有写操作都先锁任务，再锁车辆。锁内没有网络投递。
    public View dispatch(String taskId) {
        Task task = existing(db.lockTask(taskId));
        if (task.status() != QUEUED) throw new ResponseStatusException(CONFLICT, "任务已分配");
        Vehicle robot = db.candidate(gateway, strategy == Strategy.BATTERY);
        if (robot == null) return get(taskId);

        Binding binding = new Binding(id(), taskId, robot.robotId());
        Order order = new Order(taskId);
        order.assign(robot.robotId(), binding.assignmentId());
        requireOne(db.bind(binding));
        requireOne(db.updateRobot(robot, true, false));
        requireOne(db.assigned(binding, task.version() + 1, strategy.name()));
        start(task, binding, order);
        return get(taskId);
    }

    private void start(Task task, Binding binding, Order order) {
        Order.Command next = order.begin(id());
        Instruction cmd = new Instruction(next.id(), order.id, order.assignment(), order.robot(), next.action());
        requireOne(db.updateTask(task, order.state(), order.completed(), next.id()));
        requireOne(db.command(cmd, transport));
        requireOne(db.enqueue(id(), cmd));
        requireOne(db.event(order.id, task.version() + 1, "PENDING", binding, next.id()));
    }

    /** 禁止在 MQTT 模式绕过设备回报推进任务。 */
    public View confirm(Instruction result) {
        if (gateway != null) throw new ResponseStatusException(CONFLICT, "请等待设备回报");
        return complete(result, null, null);
    }

    public View receive(Instruction result, UUID session, UUID event) {
        if (gateway == null || session == null || event == null) throw new ResponseStatusException(BAD_REQUEST);
        return complete(result, session, event);
    }

    private View complete(Instruction result, UUID session, UUID event) {
        if (result.taskId() == null || result.commandId() == null || result.assignmentId() == null
                || result.robotId() == null || result.actionId() == null)
            throw new ResponseStatusException(BAD_REQUEST, "缺少命令标识");
        Task task = existing(db.lockTask(result.taskId()));
        if (task.status() != RUNNING || !task.currentCommand().equals(result.commandId())) return get(task.taskId());
        Binding binding = db.binding(task.taskId());
        if (binding == null || !binding.robotId().equals(result.robotId())
                || !binding.assignmentId().equals(result.assignmentId()))
            throw new ResponseStatusException(CONFLICT, "车辆或分配号不符");
        Vehicle robot = db.lockRobot(binding.robotId());
        if (!robot.online() || !robot.occupied() || robot.loaded() != (task.completed() >= 2))
            throw new ResponseStatusException(CONFLICT, "车辆状态需要核对");
        Order order = Order.restoreRunning(task.taskId(), robot.robotId(), binding.assignmentId(),
                task.completed(), task.currentCommand());
        if (!order.acknowledge(new Order.Command(result.commandId(), result.taskId(), result.actionId())))
            throw new ResponseStatusException(CONFLICT, "动作不符");

        if (gateway != null) {
            var link = delivery.link(robot.robotId());
            if (link == null || !gateway.equals(link.gatewayId()) || !session.toString().equals(link.sessionId())
                    || !link.fresh() || !link.matched() || delivery.progress(robot.robotId()).attempts() < 1)
                throw new ResponseStatusException(CONFLICT, "设备会话未核对");
            requireOne(delivery.receive(robot.robotId(), event.toString(), session.toString(), result.commandId()));
        }
        requireOne(db.confirm(result, transport));
        requireOne(db.finishMessage(result.commandId()));
        long version = task.version() + 1;
        requireOne(db.event(order.id, version, "ACK", binding, result.commandId()));
        boolean done = order.state() == SUCCEEDED;
        requireOne(db.updateRobot(robot, !done, !done && order.completed() >= 2));
        if (done) {
            requireOne(db.updateTask(task, order.state(), order.completed(), null));
            requireOne(db.release(binding));
            requireOne(db.event(order.id, version, "DONE", binding, result.commandId()));
        } else {
            start(task, binding, order);
        }
        return get(order.id);
    }
}
