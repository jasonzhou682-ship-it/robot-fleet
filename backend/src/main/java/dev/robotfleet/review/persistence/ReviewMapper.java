package dev.robotfleet.review.persistence;

import dev.robotfleet.delivery.persistence.DeliveryMapper;
import dev.robotfleet.dispatch.persistence.DispatchMapper;
import org.apache.ibatis.annotations.*;
import org.springframework.context.annotation.Profile;

@Mapper
@Profile("mysql")
public interface ReviewMapper {
    record Evidence(String commandId, String robotId, int attempts, String sessionId, Long stateSeq,
                    String position, Boolean loaded, Long checkedAt, boolean eligible) {}

    // 最后一次投递的有效期结束后，必须再收到独立的设备查询结果。
    @Select("""
        SELECT c.command_id,c.robot_id,o.attempts,l.session_id,l.state_seq,
          l.reported_position position,l.reported_loaded loaded,
          FLOOR(UNIX_TIMESTAMP(l.verified_at)*1000) checked_at,
          COALESCE(l.matched AND NOT l.offline AND l.missing_command=c.command_id
            AND l.verified_at>=o.next_retry_at AND l.verified_at>NOW(6)-INTERVAL 3 SECOND
            AND r.online AND r.occupied AND r.loaded=l.reported_loaded
            AND r.loaded=(t.completed>=2) AND c.action_id=CONCAT('A',t.completed+1),0) eligible
        FROM transport_task t JOIN device_command c ON c.command_id=t.current_command AND c.task_id=t.task_id
        JOIN active_assignment a ON a.assignment_id=c.assignment_id AND a.task_id=t.task_id AND a.robot_id=c.robot_id
        JOIN robot r ON r.robot_id=a.robot_id JOIN outbox o ON o.command_id=c.command_id
        LEFT JOIN robot_link l ON l.robot_id=c.robot_id AND l.gateway_id=#{gateway}
        WHERE t.task_id=#{task} AND t.status='RUNNING' AND c.status='PENDING' AND c.transport='MQTT'
          AND o.processed_at IS NULL AND o.attempts>=4
        """)
    Evidence evidence(String task, String gateway);

    @Update("""
        UPDATE outbox SET attempts=attempts+1, claimed_at=NOW(6), next_retry_at=NOW(6)+INTERVAL 3 SECOND
        WHERE command_id=#{commandId} AND processed_at IS NULL AND attempts=#{attempts}
          AND attempts>=4 AND next_retry_at<=NOW(6)
        """)
    int claim(Evidence evidence);

    @Insert("""
        INSERT INTO fleet_history(robot_id,task_id,command_id,event_type,attempt,
            operator_name,reason,session_id,state_seq,reported_position,reported_loaded,task_version)
        VALUES(#{proof.robotId},#{task.taskId},#{proof.commandId},'MANUAL_RETRY',#{proof.attempts}+1,
            #{operator},#{reason},#{proof.sessionId},#{proof.stateSeq},#{proof.position},#{proof.loaded},#{task.version})
        """)
    int audit(DispatchMapper.Task task, Evidence proof, String operator, String reason);

    @Select("""
        SELECT message_id,command_id,#{robotId} robot_id,#{sessionId} session_id,CAST(payload AS CHAR) payload
        FROM outbox WHERE command_id=#{commandId}
        """)
    DeliveryMapper.Message message(Evidence evidence);
}
