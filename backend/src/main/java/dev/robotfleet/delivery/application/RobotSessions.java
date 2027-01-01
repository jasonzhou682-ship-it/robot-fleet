package dev.robotfleet.delivery.application;

import dev.robotfleet.delivery.model.RobotState;
import dev.robotfleet.delivery.persistence.DeliveryMapper.Progress;
import dev.robotfleet.delivery.persistence.DeliveryMapper;
import dev.robotfleet.dispatch.application.DispatchService;
import dev.robotfleet.dispatch.model.Instruction;
import dev.robotfleet.dispatch.persistence.DispatchMapper;
import dev.robotfleet.task.Order.Action;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
@Profile("mysql & mqtt")
public class RobotSessions {
    private final DispatchMapper db;
    private final DeliveryMapper delivery;
    private final DispatchService service;

    public RobotSessions(DispatchMapper db, DeliveryMapper delivery, DispatchService service) {
        this.db = db;
        this.delivery = delivery;
        this.service = service;
    }

    public static boolean evidence(Action action, Boolean loaded, String position) {
        if (action == null || loaded == null) return false;
        return loaded == (action == Action.A2 || action == Action.A3)
                && (action.ordinal() < 2 ? "A" : "B").equals(position);
    }

    // 快照只判定能否继续投递。即使设备已完成当前命令，仍需原结果才能推进。
    static boolean matches(RobotState state, Progress progress) {
        Instruction last = state.last();
        if (last != null && (last.commandId() == null || !state.robotId().equals(last.robotId())
                || !evidence(last.actionId(), state.loaded(), state.position()))) return false;
        boolean idle = last == null ? Boolean.FALSE.equals(state.loaded())
                && (("R001".equals(state.robotId()) && "P1".equals(state.position()))
                    || ("R002".equals(state.robotId()) && "P2".equals(state.position())))
                : last.actionId() == Action.A4;
        if (progress == null) return idle;
        if (!"MQTT".equals(progress.transport())) return false;
        if (progress.completed() == 0 && idle)
            return last == null || !progress.taskId().equals(last.taskId());
        if (last == null || !progress.taskId().equals(last.taskId())
                || !progress.assignmentId().equals(last.assignmentId())) return false;
        int steps = last.actionId().ordinal() + 1;
        return (steps == progress.completed() && last.commandId().equals(progress.previousCommand()))
                || (steps == progress.completed() + 1 && last.commandId().equals(progress.currentCommand())
                    && progress.attempts() > 0);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void verify(RobotState state) {
        if (state.sessionId() == null || state.seq() < 1 || db.lockRobot(state.robotId()) == null) return;
        String session = state.sessionId().toString();
        var previous = delivery.link(state.robotId());
        if (previous != null && session.equals(previous.sessionId()) && state.seq() <= previous.stateSeq()) return;
        var progress = delivery.progress(state.robotId());
        boolean matched = matches(state, progress);
        if (previous != null && !previous.fresh() && !previous.offline())
            delivery.history(state.robotId(), "OFFLINE");
        if (!matched) {
            if (previous == null || previous.matched() || previous.offline() || !previous.fresh())
                delivery.history(state.robotId(), "CONFLICT");
        } else if (previous != null) {
            if (!previous.matched() || !previous.fresh() || previous.offline())
                delivery.history(state.robotId(), "RECOVERED");
            else if (!session.equals(previous.sessionId()) || !service.gateway().equals(previous.gatewayId()))
                delivery.history(state.robotId(), "RECONNECTED");
        }
        delivery.record(state.robotId(), service.gateway(), session, state.seq(), matched);
        // 已报告完成当前动作时，即使缺少结果记录也不得据此补发。
        boolean missing = matched && progress != null && progress.attempts() >= 4
                && progress.currentCommand().equals(state.missingCommand())
                && (state.last() == null || !progress.currentCommand().equals(state.last().commandId()));
        delivery.evidence(state, missing ? state.missingCommand() : null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void checkTimeout(String robot, boolean disconnected) {
        db.lockRobot(robot);
        var link = delivery.link(robot);
        if (link != null && !link.offline() && (disconnected || !link.fresh())
                && delivery.disconnect(robot) == 1)
            delivery.history(robot, "OFFLINE");
    }

    @Transactional
    public boolean claim(DeliveryMapper.Message message, String gateway) {
        if (delivery.claim(message, gateway) != 1) return false;
        delivery.retry(message.messageId());
        return true;
    }
}
