package dev.robotfleet.dispatch.persistence;

import dev.robotfleet.dispatch.model.Instruction;
import dev.robotfleet.task.Order.State;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.springframework.context.annotation.Profile;

import java.util.List;

/**
 * 持久化派单的数据访问接口（MyBatis Mapper，仅 {@code mysql} profile 注册）。
 *
 * <p>覆盖任务、车辆、有效分配、设备命令、待发消息（outbox）和任务事件的读写；写流程先由
 * {@code lockTask}/{@code lockRobot}/{@code candidate} 以 SELECT ... FOR UPDATE 锁住任务或车辆行，
 * 其余 UPDATE 使用条件更新（校验 version 或旧状态）并返回受影响行数，由 {@code DispatchService}
 * 用“行数必须为 1”的规则判断并发冲突。表结构见 db/migration/V1__dispatch.sql 及后续迁移。
 */
@Mapper
@Profile("mysql")
public interface DispatchMapper {
    /**
     * 任务行（transport_task）。
     *
     * @param taskId         任务号（UUID）
     * @param status         任务状态 QUEUED / RUNNING / SUCCEEDED（数据库 CHECK 约束只允许这三种）
     * @param completed      已确认完成的动作数（0~4）
     * @param currentCommand 当前待确认的命令号；排队和已完成时为 null
     * @param version        乐观锁版本号，每次条件更新加一
     */
    record Task(String taskId, State status, int completed, String currentCommand, long version) {}
    /**
     * 车辆行（robot）。
     *
     * @param robotId  车辆编号
     * @param online   是否在线
     * @param loaded   是否载货
     * @param occupied 是否被占用（有有效分配）
     * @param version  乐观锁版本号
     */
    record Vehicle(String robotId, boolean online, boolean loaded, boolean occupied, long version) {}
    /**
     * 有效分配（active_assignment）：同一时刻每个任务、每辆车最多一条。
     *
     * @param assignmentId 分配号（UUID）
     * @param taskId       任务号
     * @param robotId      车辆编号
     */
    record Binding(String assignmentId, String taskId, String robotId) {}
    /**
     * 一条任务事件的写入参数（task_event）。
     *
     * @param taskVersion  事件对应的任务版本（与 UNIQUE(task_id, task_version, event_type) 配合）
     * @param eventType    事件类型：CREATE / ASSIGN / PENDING / ACK / DONE
     * @param robotId      相关车辆，可空
     * @param assignmentId 相关分配号，可空
     * @param commandId    相关命令号，可空
     */
    record Event(long taskVersion, String eventType, String robotId, String assignmentId, String commandId) {}

    // 请求键由客户端生成。重试时保留首次创建的任务号。
    /**
     * 按请求键幂等插入任务：插入候选任务号与请求键；若请求键已存在（重复请求），
     * ON DUPLICATE KEY UPDATE request_key=request_key 让它不插入新行也不报错，之后由 {@link #byRequest} 查回原任务号。
     */
    @Insert("""
        INSERT INTO transport_task(task_id,request_key) VALUES(#{id},#{request})
        ON DUPLICATE KEY UPDATE request_key=request_key
        """)
    void create(String id, String request);

    /** 按请求键查任务号：重复请求时返回首次创建的那个任务号。 */
    @Select("SELECT task_id FROM transport_task WHERE request_key=#{request}")
    String byRequest(String request);

    /** 任务行的通用查询列，供 find 与 lockTask 复用的 SQL 片段。 */
    String TASK = "SELECT task_id,status,completed,current_command,version FROM transport_task WHERE task_id=#{id}";
    /** 按任务号查询任务行（不加锁）。 */
    @Select(TASK)
    Task find(String id);

    /** 查询最近 100 条任务，按创建时间倒序、任务号倒序。 */
    @Select("""
        SELECT task_id,status,completed,current_command,version FROM transport_task
        ORDER BY created_at DESC, task_id DESC LIMIT 100
        """)
    List<Task> recent();

    /** 按命令号查询仍处于 PENDING 的设备命令并转成 {@link Instruction}；不存在或已确认时返回 null。 */
    @Select("""
        SELECT command_id,task_id,assignment_id,robot_id,action_id FROM device_command
        WHERE command_id=#{id} AND status='PENDING'
        """)
    Instruction pending(String id);

    /** 按任务号查询并加排他行锁（SELECT ... FOR UPDATE），用于派单和确认前串行化同一任务的写操作。 */
    @Select(TASK + " FOR UPDATE")
    Task lockTask(String id);

    /** 查询某任务当前的有效分配（无则返回 null）。 */
    @Select("SELECT assignment_id,task_id,robot_id FROM active_assignment WHERE task_id=#{id}")
    Binding binding(String id);

    /** 查询某任务的全部事件，按 event_id 升序（发生顺序）。 */
    @Select("""
        SELECT task_version,event_type,robot_id,assignment_id,command_id
        FROM task_event WHERE task_id=#{id} ORDER BY event_id
        """)
    List<Event> events(String id);

    /** 取队首：最早创建的仍在排队的任务号（按创建时间、任务号升序取第一条）。 */
    @Select("SELECT task_id FROM transport_task WHERE status='QUEUED' ORDER BY created_at,task_id LIMIT 1")
    String head();

    /**
     * 选出并锁定一辆可分配车辆（SELECT ... FOR UPDATE，取排序第一条）。条件：在线、未占用、空载；
     * 当 {@code gateway} 非空（MQTT 模式）时，还要求该车存在属于本网关、已核对（matched=1）且 3 秒内
     * 有快照的链路。排序：{@code batteryFirst} 为 true（高电量策略）时按电量降序，否则电量为 0（等价不排序），
     * 再按车辆编号升序（同分处理）；与内存模拟的 {@code Dispatcher} 策略一致。
     */
    @Select("""
        SELECT robot_id,online,loaded,occupied,version FROM robot r
        WHERE online=1 AND occupied=0 AND loaded=0 AND (#{gateway} IS NULL OR EXISTS (
            SELECT 1 FROM robot_link l WHERE l.robot_id=r.robot_id AND l.gateway_id=#{gateway}
            AND l.matched=1 AND l.verified_at > CURRENT_TIMESTAMP(6) - INTERVAL 3 SECOND))
        ORDER BY CASE WHEN #{batteryFirst} THEN battery ELSE 0 END DESC,robot_id LIMIT 1 FOR UPDATE
        """)
    Vehicle candidate(String gateway, boolean batteryFirst);

    /** 写入一条 ASSIGN 事件（带本次选车使用的策略名 strategy），返回受影响行数。 */
    @Insert("""
        INSERT INTO task_event(task_id,task_version,event_type,robot_id,assignment_id,strategy)
        VALUES(#{binding.taskId},#{version},'ASSIGN',#{binding.robotId},#{binding.assignmentId},#{strategy})
        """)
    int assigned(Binding binding, long version, String strategy);

    /** 按车辆号查询并加排他行锁（SELECT ... FOR UPDATE）。 */
    @Select("SELECT robot_id,online,loaded,occupied,version FROM robot WHERE robot_id=#{id} FOR UPDATE")
    Vehicle lockRobot(String id);

    /** 插入一条有效分配；task_id 与 robot_id 各有唯一约束，保证一个任务/一台车同一时刻最多一条有效分配。 */
    @Insert("""
        INSERT INTO active_assignment(assignment_id,task_id,robot_id)
        VALUES(#{assignmentId},#{taskId},#{robotId})
        """)
    int bind(Binding binding);

    /** 释放有效分配：按分配号、任务号、车辆号三字段匹配删除，返回受影响行数（应为 1）。 */
    @Delete("DELETE FROM active_assignment WHERE assignment_id=#{assignmentId} AND task_id=#{taskId} AND robot_id=#{robotId}")
    int release(Binding binding);

    /**
     * 条件更新车辆的占用与载货状态并把 version 加一。WHERE 要求车辆在线、版本号等于旧值、
     * 且旧的占用/载货状态未被其他人改过；返回 1 表示更新成功，0 表示并发冲突。
     */
    @Update("""
        UPDATE robot SET occupied=#{occupied}, loaded=#{loaded}, version=version+1
        WHERE robot_id=#{robot.robotId} AND version=#{robot.version} AND online=1
        AND occupied=#{robot.occupied} AND loaded=#{robot.loaded}
        """)
    int updateRobot(Vehicle robot, boolean occupied, boolean loaded);

    /**
     * 条件更新任务的状态、已完成动作数和当前命令号并把 version 加一。
     * WHERE 要求版本号和旧状态都与读取时一致；返回 1 成功，0 表示并发冲突。
     */
    @Update("""
        UPDATE transport_task SET status=#{status},completed=#{completed},current_command=#{command},version=version+1
        WHERE task_id=#{task.taskId} AND version=#{task.version} AND status=#{task.status}
        """)
    int updateTask(Task task, State status, int completed, String command);

    /** 插入一条 PENDING 的设备命令（记录投递方式 MANUAL/MQTT）；UNIQUE(task_id, action_id) 保证一个任务每个动作只有一条命令。 */
    @Insert("""
        INSERT INTO device_command(command_id,task_id,assignment_id,robot_id,action_id,transport)
        VALUES(#{cmd.commandId},#{cmd.taskId},#{cmd.assignmentId},#{cmd.robotId},#{cmd.actionId},#{transport})
        """)
    int command(Instruction cmd, String transport);

    /** 插入一条 outbox 待发消息：消息号为随机 UUID，载荷是该命令五个字段组成的 JSON。 */
    @Insert("""
        INSERT INTO outbox(message_id,command_id,payload)
        VALUES(#{message},#{cmd.commandId},JSON_OBJECT('commandId',#{cmd.commandId},'taskId',#{cmd.taskId},
            'assignmentId',#{cmd.assignmentId},'robotId',#{cmd.robotId},'actionId',#{cmd.actionId}))
        """)
    int enqueue(String message, Instruction cmd);

    /**
     * 条件把设备命令置为 SUCCEEDED：要求命令号、任务号、分配号、车辆号、动作都与回报一致，
     * 且仍为 PENDING、投递方式匹配；返回 1 成功，0 表示命令不存在/已确认/内容不符。
     */
    @Update("""
        UPDATE device_command SET status='SUCCEEDED' WHERE command_id=#{cmd.commandId} AND task_id=#{cmd.taskId}
        AND assignment_id=#{cmd.assignmentId} AND robot_id=#{cmd.robotId} AND action_id=#{cmd.actionId}
        AND status='PENDING' AND transport=#{transport}
        """)
    int confirm(Instruction cmd, String transport);

    /** 把某命令对应的 outbox 待发消息标记为已处理（processed_at=当前时间），只处理仍未处理的消息。 */
    @Update("UPDATE outbox SET processed_at=CURRENT_TIMESTAMP(6) WHERE command_id=#{id} AND processed_at IS NULL")
    int finishMessage(String id);

    /** 写入一条任务事件（task_version、事件类型、车辆、分配号、命令号）；UNIQUE(task_id, task_version, event_type) 防止重复写同版本同类事件。 */
    @Insert("""
        INSERT INTO task_event(task_id,task_version,event_type,robot_id,assignment_id,command_id)
        VALUES(#{id},#{version},#{type},#{binding.robotId},#{binding.assignmentId},#{command})
        """)
    int event(String id, long version, String type, Binding binding, String command);
}
