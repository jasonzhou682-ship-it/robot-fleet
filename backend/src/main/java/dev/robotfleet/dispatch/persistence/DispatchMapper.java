package dev.robotfleet.dispatch.persistence;

import dev.robotfleet.dispatch.model.Instruction;
import dev.robotfleet.task.Order.State;
import org.apache.ibatis.annotations.*;
import org.springframework.context.annotation.Profile;

import java.util.List;

@Mapper
@Profile("mysql")
public interface DispatchMapper {
    record Task(String taskId, State status, int completed, String currentCommand, long version) {}
    record Vehicle(String robotId, boolean online, boolean loaded, boolean occupied, long version) {}
    record Binding(String assignmentId, String taskId, String robotId) {}
    record Event(long taskVersion, String eventType, String robotId, String assignmentId, String commandId) {}

    // 请求键由客户端生成。重试时保留首次创建的任务号。
    @Insert("""
        INSERT INTO transport_task(task_id,request_key) VALUES(#{id},#{request})
        ON DUPLICATE KEY UPDATE request_key=request_key
        """)
    void create(String id, String request);

    @Select("SELECT task_id FROM transport_task WHERE request_key=#{request}")
    String byRequest(String request);

    String TASK = "SELECT task_id,status,completed,current_command,version FROM transport_task WHERE task_id=#{id}";
    @Select(TASK)
    Task find(String id);

    @Select("""
        SELECT task_id,status,completed,current_command,version FROM transport_task
        ORDER BY created_at DESC, task_id DESC LIMIT 100
        """)
    List<Task> recent();

    @Select("""
        SELECT command_id,task_id,assignment_id,robot_id,action_id FROM device_command
        WHERE command_id=#{id} AND status='PENDING'
        """)
    Instruction pending(String id);

    @Select(TASK + " FOR UPDATE")
    Task lockTask(String id);

    @Select("SELECT assignment_id,task_id,robot_id FROM active_assignment WHERE task_id=#{id}")
    Binding binding(String id);

    @Select("""
        SELECT task_version,event_type,robot_id,assignment_id,command_id
        FROM task_event WHERE task_id=#{id} ORDER BY event_id
        """)
    List<Event> events(String id);

    @Select("SELECT task_id FROM transport_task WHERE status='QUEUED' ORDER BY created_at,task_id LIMIT 1")
    String head();

    @Select("""
        SELECT robot_id,online,loaded,occupied,version FROM robot r
        WHERE online=1 AND occupied=0 AND loaded=0 AND (#{gateway} IS NULL OR EXISTS (
            SELECT 1 FROM robot_link l WHERE l.robot_id=r.robot_id AND l.gateway_id=#{gateway}
            AND l.matched=1 AND l.verified_at > CURRENT_TIMESTAMP(6) - INTERVAL 3 SECOND))
        ORDER BY CASE WHEN #{batteryFirst} THEN battery ELSE 0 END DESC,robot_id LIMIT 1 FOR UPDATE
        """)
    Vehicle candidate(String gateway, boolean batteryFirst);

    @Insert("""
        INSERT INTO task_event(task_id,task_version,event_type,robot_id,assignment_id,strategy)
        VALUES(#{binding.taskId},#{version},'ASSIGN',#{binding.robotId},#{binding.assignmentId},#{strategy})
        """)
    int assigned(Binding binding, long version, String strategy);

    @Select("SELECT robot_id,online,loaded,occupied,version FROM robot WHERE robot_id=#{id} FOR UPDATE")
    Vehicle lockRobot(String id);

    @Insert("""
        INSERT INTO active_assignment(assignment_id,task_id,robot_id)
        VALUES(#{assignmentId},#{taskId},#{robotId})
        """)
    int bind(Binding binding);

    @Delete("DELETE FROM active_assignment WHERE assignment_id=#{assignmentId} AND task_id=#{taskId} AND robot_id=#{robotId}")
    int release(Binding binding);

    @Update("""
        UPDATE robot SET occupied=#{occupied}, loaded=#{loaded}, version=version+1
        WHERE robot_id=#{robot.robotId} AND version=#{robot.version} AND online=1
        AND occupied=#{robot.occupied} AND loaded=#{robot.loaded}
        """)
    int updateRobot(Vehicle robot, boolean occupied, boolean loaded);

    @Update("""
        UPDATE transport_task SET status=#{status},completed=#{completed},current_command=#{command},version=version+1
        WHERE task_id=#{task.taskId} AND version=#{task.version} AND status=#{task.status}
        """)
    int updateTask(Task task, State status, int completed, String command);

    @Insert("""
        INSERT INTO device_command(command_id,task_id,assignment_id,robot_id,action_id,transport)
        VALUES(#{cmd.commandId},#{cmd.taskId},#{cmd.assignmentId},#{cmd.robotId},#{cmd.actionId},#{transport})
        """)
    int command(Instruction cmd, String transport);

    @Insert("""
        INSERT INTO outbox(message_id,command_id,payload)
        VALUES(#{message},#{cmd.commandId},JSON_OBJECT('commandId',#{cmd.commandId},'taskId',#{cmd.taskId},
            'assignmentId',#{cmd.assignmentId},'robotId',#{cmd.robotId},'actionId',#{cmd.actionId}))
        """)
    int enqueue(String message, Instruction cmd);

    @Update("""
        UPDATE device_command SET status='SUCCEEDED' WHERE command_id=#{cmd.commandId} AND task_id=#{cmd.taskId}
        AND assignment_id=#{cmd.assignmentId} AND robot_id=#{cmd.robotId} AND action_id=#{cmd.actionId}
        AND status='PENDING' AND transport=#{transport}
        """)
    int confirm(Instruction cmd, String transport);

    @Update("UPDATE outbox SET processed_at=CURRENT_TIMESTAMP(6) WHERE command_id=#{id} AND processed_at IS NULL")
    int finishMessage(String id);

    @Insert("""
        INSERT INTO task_event(task_id,task_version,event_type,robot_id,assignment_id,command_id)
        VALUES(#{id},#{version},#{type},#{binding.robotId},#{binding.assignmentId},#{command})
        """)
    int event(String id, long version, String type, Binding binding, String command);
}
