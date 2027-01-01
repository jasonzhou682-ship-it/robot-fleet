package dev.robotfleet.dashboard.persistence;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.springframework.context.annotation.Profile;

import java.util.List;

@Mapper
@Profile("mysql")
public interface DashboardMapper {
    record Counts(long queued, long running, long succeeded) {}
    record Robot(String robotId, String connection, boolean loaded, String taskId, int completed,
                 String actionId, Integer attempts, Long stateSeq, Long lastSeen, int battery) {}
    record Job(String taskId, String status, int completed, long created, String robotId, int retries) {}
    record Step(String actionId, String commandId, String status, String transport, int attempts) {}
    record Entry(long time, String type, String robotId, String taskId, String actionId, Integer attempt,
                 String operatorName, String reason, Long stateSeq, String position, Boolean loaded) {}
    record Cursor(long event, long history, long heartbeat, long claims) {}

    @Select("""
        SELECT (SELECT COALESCE(MAX(event_id),0) FROM task_event) AS event,
               (SELECT COALESCE(MAX(id),0) FROM fleet_history) AS history,
               (SELECT COALESCE(MAX(UNIX_TIMESTAMP(verified_at)*1000000),0) FROM robot_link) AS heartbeat,
               (SELECT COALESCE(SUM(attempts),0) FROM outbox WHERE processed_at IS NULL) AS claims
        """)
    Cursor cursor();

    @Select("""
        SELECT COUNT(IF(status='QUEUED',1,NULL)) queued, COUNT(IF(status='RUNNING',1,NULL)) running,
               COUNT(IF(status='SUCCEEDED',1,NULL)) succeeded FROM transport_task
        """)
    Counts counts();

    @Select("""
        SELECT r.robot_id,
          CASE WHEN #{gateway} IS NULL THEN 'MANUAL'
               WHEN l.robot_id IS NULL THEN 'UNKNOWN'
               WHEN l.offline OR l.verified_at<=NOW(6)-INTERVAL 3 SECOND THEN 'OFFLINE'
               WHEN NOT l.matched THEN 'CONFLICT' ELSE 'ONLINE' END AS connection,
          r.loaded,a.task_id,COALESCE(t.completed,0) completed,c.action_id,o.attempts,l.state_seq,
          FLOOR(UNIX_TIMESTAMP(l.verified_at)*1000) last_seen,r.battery
        FROM robot r LEFT JOIN robot_link l ON l.robot_id=r.robot_id AND l.gateway_id=#{gateway}
        LEFT JOIN active_assignment a ON a.robot_id=r.robot_id
        LEFT JOIN transport_task t ON a.task_id=t.task_id
        LEFT JOIN device_command c ON c.command_id=t.current_command
        LEFT JOIN outbox o ON c.command_id=o.command_id ORDER BY r.robot_id
        """)
    List<Robot> robots(String gateway);

    String JOB = """
        SELECT t.task_id,t.status,t.completed,FLOOR(UNIX_TIMESTAMP(t.created_at)*1000) created,
          (SELECT robot_id FROM device_command WHERE task_id=t.task_id AND action_id='A1') robot_id,
          (SELECT COALESCE(SUM(GREATEST(o.attempts-1,0)),0) FROM device_command c
            JOIN outbox o USING(command_id) WHERE c.task_id=t.task_id) retries
        FROM transport_task t
        """;

    @Select(JOB + """
        WHERE (#{filter}='ALL' OR t.status=#{filter})
        ORDER BY t.created_at DESC,t.task_id DESC LIMIT 8 OFFSET #{offset}
        """)
    List<Job> page(String filter, long offset);

    @Select(JOB + " WHERE t.task_id=#{id}")
    Job job(String id);

    @Select("""
        SELECT c.action_id,c.command_id,c.status,c.transport,o.attempts
        FROM device_command c JOIN outbox o USING(command_id)
        WHERE c.task_id=#{id} ORDER BY c.action_id
        """)
    List<Step> steps(String id);

    String INCIDENTS = """
        SELECT h.occurred_at,h.event_type,h.robot_id,h.task_id,c.action_id,h.attempt,h.id,1 source_id,
               h.operator_name,h.reason,h.state_seq,h.reported_position,h.reported_loaded
        FROM fleet_history h LEFT JOIN device_command c ON h.command_id=c.command_id
        """;
    String ENTRIES = """
        SELECT FLOOR(UNIX_TIMESTAMP(occurred_at)*1000) AS time,event_type AS type,
               robot_id,task_id,action_id,attempt,operator_name,reason,state_seq,
               reported_position AS position,reported_loaded AS loaded FROM (
        """;
    @Select(ENTRIES + INCIDENTS + """
        WHERE h.task_id=#{id} UNION ALL
        SELECT e.occurred_at,e.event_type,e.robot_id,e.task_id,c.action_id,NULL,e.event_id,0,NULL,NULL,NULL,NULL,NULL
        FROM task_event e LEFT JOIN device_command c ON e.command_id=c.command_id WHERE e.task_id=#{id}
        ) entries ORDER BY occurred_at DESC,source_id DESC,id DESC
        """)
    List<Entry> events(String id);

    @Select(ENTRIES + INCIDENTS + ") entries ORDER BY id DESC LIMIT 50")
    List<Entry> history();
}
