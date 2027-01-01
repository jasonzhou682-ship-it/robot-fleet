package dev.robotfleet.delivery.persistence;

import dev.robotfleet.delivery.model.RobotState;
import org.apache.ibatis.annotations.*;
import org.springframework.context.annotation.Profile;

import java.util.List;

@Mapper
@Profile("mysql")
public interface DeliveryMapper {
    record Link(String gatewayId, String sessionId, long stateSeq, boolean matched, boolean fresh, boolean offline) {}
    record Progress(String taskId, String assignmentId, String currentCommand, int completed,
                    String previousCommand, String transport, int attempts) {}
    record Message(String messageId, String commandId, String robotId, String sessionId, String payload) {}
    record RobotStatus(String robotId, boolean occupied, boolean loaded, String taskId, String commandId,
                       String transport, Integer attempts, String sessionId, Long stateSeq, boolean verified) {}

    @Select("""
        SELECT r.robot_id,r.occupied,r.loaded,a.task_id,c.command_id,c.transport,o.attempts,l.session_id,l.state_seq,
          COALESCE(l.matched=1 AND l.verified_at>NOW(6)-INTERVAL 3 SECOND,0) AS verified
        FROM robot r LEFT JOIN robot_link l ON l.robot_id=r.robot_id AND l.gateway_id=#{gateway}
        LEFT JOIN active_assignment a ON a.robot_id=r.robot_id
        LEFT JOIN transport_task t ON t.task_id=a.task_id
        LEFT JOIN device_command c ON c.command_id=t.current_command
        LEFT JOIN outbox o ON o.command_id=c.command_id ORDER BY r.robot_id
        """)
    List<RobotStatus> robots(String gateway);

    @Select("""
        SELECT gateway_id,session_id,state_seq,matched,verified_at > NOW(6) - INTERVAL 3 SECOND AS fresh,offline
        FROM robot_link WHERE robot_id=#{robot}
        """)
    Link link(String robot);

    @Select("""
        SELECT t.task_id,a.assignment_id,t.current_command,t.completed,
          (SELECT p.command_id FROM device_command p WHERE p.task_id=t.task_id
           AND p.action_id=CONCAT('A',t.completed)) AS previous_command,c.transport,o.attempts
        FROM active_assignment a JOIN transport_task t ON t.task_id=a.task_id
        JOIN device_command c ON c.command_id=t.current_command JOIN outbox o ON o.command_id=c.command_id
        WHERE a.robot_id=#{robot}
        """)
    Progress progress(String robot);

    @Insert("""
        INSERT INTO robot_link(robot_id,gateway_id,session_id,state_seq,verified_at,matched)
        VALUES(#{robot},#{gateway},#{session},#{seq},NOW(6),#{matched})
        ON DUPLICATE KEY UPDATE gateway_id=#{gateway},session_id=#{session},state_seq=#{seq},
        verified_at=NOW(6),matched=#{matched},offline=0
        """)
    void record(String robot, String gateway, String session, long seq, boolean matched);

    @Update("""
        UPDATE robot_link SET missing_command=#{missing},reported_position=#{state.position},
          reported_loaded=#{state.loaded} WHERE robot_id=#{state.robotId}
        """)
    void evidence(RobotState state, String missing);

    @Update("UPDATE robot_link SET matched=0,offline=1 WHERE robot_id=#{robot} AND offline=0")
    int disconnect(String robot);

    @Insert("""
        INSERT INTO fleet_history(robot_id, task_id, command_id, event_type)
        SELECT r.robot_id,a.task_id,t.current_command,#{type}
        FROM robot r LEFT JOIN active_assignment a ON a.robot_id=r.robot_id
        LEFT JOIN transport_task t ON t.task_id=a.task_id WHERE r.robot_id=#{robot}
        """)
    void history(String robot, String type);

    @Insert("""
        INSERT INTO fleet_history(robot_id,task_id,command_id,event_type,attempt)
        SELECT c.robot_id,c.task_id,c.command_id,'RETRY',o.attempts
        FROM outbox o JOIN device_command c USING(command_id)
        WHERE o.message_id=#{messageId} AND o.attempts>1
        """)
    void retry(String messageId);

    @Select("""
        SELECT o.message_id,c.command_id,c.robot_id,l.session_id,CAST(o.payload AS CHAR) AS payload
        FROM outbox o JOIN device_command c ON c.command_id=o.command_id
        JOIN robot_link l ON l.robot_id=c.robot_id JOIN transport_task t ON t.task_id=c.task_id
        JOIN active_assignment a ON a.assignment_id=c.assignment_id AND a.robot_id=c.robot_id AND a.task_id=t.task_id
        WHERE o.processed_at IS NULL AND o.attempts<4 AND o.next_retry_at<=NOW(6)
          AND c.status='PENDING' AND c.transport='MQTT' AND t.current_command=c.command_id
          AND l.gateway_id=#{gateway} AND l.matched=1 AND l.verified_at>NOW(6)-INTERVAL 3 SECOND
          AND (o.claimed_at IS NULL OR l.verified_at>o.claimed_at)
        ORDER BY o.next_retry_at LIMIT 16
        """)
    List<Message> due(String gateway);

    // 条件更新提交即领取。超时仅允许重新领取，绝不解除任务绑定。
    @Update("""
        UPDATE outbox o JOIN device_command c ON c.command_id=o.command_id
        JOIN robot_link l ON l.robot_id=c.robot_id
        SET o.attempts=o.attempts+1,o.claimed_at=NOW(6),o.next_retry_at=NOW(6)+INTERVAL 3 SECOND
        WHERE o.message_id=#{msg.messageId} AND o.processed_at IS NULL AND o.attempts<4
          AND o.next_retry_at<=NOW(6) AND c.status='PENDING' AND c.transport='MQTT'
          AND l.session_id=#{msg.sessionId} AND l.gateway_id=#{gateway} AND l.matched=1
          AND l.verified_at>NOW(6)-INTERVAL 3 SECOND
          AND (o.claimed_at IS NULL OR l.verified_at>o.claimed_at)
        """)
    int claim(Message msg, String gateway);

    @Insert("""
        INSERT INTO inbox(robot_id,event_id,session_id,command_id)
        VALUES(#{robot},#{event},#{session},#{command})
        """)
    int receive(String robot, String event, String session, String command);
}
