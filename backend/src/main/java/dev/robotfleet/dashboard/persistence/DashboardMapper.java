package dev.robotfleet.dashboard.persistence;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.springframework.context.annotation.Profile;

import java.util.List;

/**
 * 调度台查询的数据访问接口（MyBatis Mapper，仅 {@code mysql} profile 注册）。
 *
 * <p>所有 SQL 都是只读查询：任务统计、车辆实时状态（关联机器人链路、当前分配、当前任务、
 * 当前命令和待发消息的领取次数）、任务分页列表、单个任务、动作步骤、任务时间线
 * （任务事件与异常历史合并）以及全车队最近历史。表结构见 db/migration 下的 V1~V5 脚本。
 */
@Mapper
@Profile("mysql")
public interface DashboardMapper {
    /** 三种状态的任务数量。 */
    record Counts(long queued, long running, long succeeded) {}
    /**
     * 车辆状态行（调度台的车辆卡片）。
     *
     * @param robotId    车辆编号
     * @param connection 连接状态：MANUAL 未启用 MQTT 网关；UNKNOWN 还没有链路记录；
     *                   OFFLINE 已标记离线或超过 3 秒未核对；CONFLICT 最近快照与进度不符（matched=0）；
     *                   ONLINE 已核对且 3 秒内有快照
     * @param loaded     车辆载货状态
     * @param taskId     当前有效分配的任务号（无分配为 null）
     * @param completed  该任务已确认完成的动作数（无任务为 0）
     * @param actionId   当前待确认命令的动作（无当前命令为 null）
     * @param attempts   当前命令已被领取的投递次数（无记录为 null）
     * @param stateSeq   设备最近一次快照的序号（无链路为 null）
     * @param lastSeen   最近一次核对的时刻（毫秒时间戳，无链路为 null）
     * @param battery    电量
     */
    record Robot(String robotId, String connection, boolean loaded, String taskId, int completed,
                 String actionId, Integer attempts, Long stateSeq, Long lastSeen, int battery) {}
    /**
     * 任务列表/详情的一行。
     *
     * @param taskId    任务号
     * @param status    任务状态（QUEUED / RUNNING / SUCCEEDED）
     * @param completed 已确认完成的动作数（0~4）
     * @param created   创建时刻（毫秒时间戳）
     * @param robotId   执行该任务的车辆（由 A1 命令反查，未分配为 null）
     * @param retries   重试次数：各命令的投递次数减一之和，最低为 0（即首次领取不计）
     */
    record Job(String taskId, String status, int completed, long created, String robotId, int retries) {}
    /**
     * 任务的单个动作步骤。
     *
     * @param actionId  动作号（A1~A4）
     * @param commandId 命令号
     * @param status    命令状态：PENDING 待确认 / SUCCEEDED 已确认
     * @param transport 投递方式：MANUAL 手动确认 / MQTT 设备投递
     * @param attempts  该命令待发消息已被领取的投递次数
     */
    record Step(String actionId, String commandId, String status, String transport, int attempts) {}
    /**
     * 时间线条目（任务事件或异常历史记录，两者合并后的统一行）。
     *
     * @param time         发生时刻（毫秒时间戳）
     * @param type         事件类型（CREATE / ASSIGN / PENDING / ACK / DONE、OFFLINE / CONFLICT / RECOVERED /
     *                     RECONNECTED / RETRY / MANUAL_RETRY 等）
     * @param robotId      相关车辆编号，可空
     * @param taskId       相关任务号，可空
     * @param actionId     相关动作（经命令号关联得到），可空
     * @param attempt      第几次领取（仅异常历史记录有），可空
     * @param operatorName 人工补发的操作人（仅 MANUAL_RETRY 有），可空
     * @param reason       人工补发的核对原因，可空
     * @param stateSeq     当时设备快照的序号，可空
     * @param position     当时设备上报的位置，可空
     * @param loaded       当时设备上报的载荷，可空
     */
    record Entry(long time, String type, String robotId, String taskId, String actionId, Integer attempt,
                 String operatorName, String reason, Long stateSeq, String position, Boolean loaded) {}
    /**
     * 数据库变化游标：四项各自取一个聚合值，任何一项变化都意味着页面数据需要刷新。
     *
     * @param event     任务事件表最大事件号（task_event）
     * @param history   异常历史表最大序号（fleet_history）
     * @param heartbeat 车辆链路最近核对时间（微秒）
     * @param claims    未处理待发消息的领取次数总和（outbox）
     */
    record Cursor(long event, long history, long heartbeat, long claims) {}

    /**
     * 查询变化游标：四个子查询分别取事件、历史、心跳和未处理待发消息领取次数的当前值，
     * 用 COALESCE 兜底为 0，任何一项变化都会让游标改变，前端据此重读页面快照。
     */
    @Select("""
        SELECT (SELECT COALESCE(MAX(event_id),0) FROM task_event) AS event,
               (SELECT COALESCE(MAX(id),0) FROM fleet_history) AS history,
               (SELECT COALESCE(MAX(UNIX_TIMESTAMP(verified_at)*1000000),0) FROM robot_link) AS heartbeat,
               (SELECT COALESCE(SUM(attempts),0) FROM outbox WHERE processed_at IS NULL) AS claims
        """)
    Cursor cursor();

    /** 统计三种状态的任务数量（COUNT(IF(...)) 只统计条件为真的行）。 */
    @Select("""
        SELECT COUNT(IF(status='QUEUED',1,NULL)) queued, COUNT(IF(status='RUNNING',1,NULL)) running,
               COUNT(IF(status='SUCCEEDED',1,NULL)) succeeded FROM transport_task
        """)
    Counts counts();

    /**
     * 查询全部车辆的状态行。按 {@code gateway} 关联本网关的 robot_link 链路和当前分配/任务/当前命令/待发消息。
     * connection 按优先级推导：未启用网关 → MANUAL；无链路 → UNKNOWN；已标记离线或最近核对超过 3 秒 → OFFLINE；
     * matched=0 → CONFLICT；否则 ONLINE。结果按车辆编号排序。
     */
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

    /** 任务列表与单任务查询共用的列：任务基本字段、创建时刻（毫秒）、执行车辆（A1 命令对应的车辆号）和重试次数。 */
    String JOB = """
        SELECT t.task_id,t.status,t.completed,FLOOR(UNIX_TIMESTAMP(t.created_at)*1000) created,
          (SELECT robot_id FROM device_command WHERE task_id=t.task_id AND action_id='A1') robot_id,
          (SELECT COALESCE(SUM(GREATEST(o.attempts-1,0)),0) FROM device_command c
            JOIN outbox o USING(command_id) WHERE c.task_id=t.task_id) retries
        FROM transport_task t
        """;

    /** 分页查询任务列表：按筛选的状态过滤（ALL 不过滤），创建时间倒序、任务号倒序，每页 8 条（LIMIT 8 OFFSET offset）。 */
    @Select(JOB + """
        WHERE (#{filter}='ALL' OR t.status=#{filter})
        ORDER BY t.created_at DESC,t.task_id DESC LIMIT 8 OFFSET #{offset}
        """)
    List<Job> page(String filter, long offset);

    /** 按任务号查询单个任务行。 */
    @Select(JOB + " WHERE t.task_id=#{id}")
    Job job(String id);

    /** 查询某任务的全部动作步骤（命令 + 待发消息的领取次数），按动作号 A1~A4 升序。 */
    @Select("""
        SELECT c.action_id,c.command_id,c.status,c.transport,o.attempts
        FROM device_command c JOIN outbox o USING(command_id)
        WHERE c.task_id=#{id} ORDER BY c.action_id
        """)
    List<Step> steps(String id);

    /** 时间线里“异常与恢复历史”部分的 SELECT（fleet_history 经命令号关联出动作号），作为 UNION 的第一段。 */
    String INCIDENTS = """
        SELECT h.occurred_at,h.event_type,h.robot_id,h.task_id,c.action_id,h.attempt,h.id,1 source_id,
               h.operator_name,h.reason,h.state_seq,h.reported_position,h.reported_loaded
        FROM fleet_history h LEFT JOIN device_command c ON h.command_id=c.command_id
        """;
    /** 时间线条目的统一外层 SELECT：把时间转成毫秒，并统一两种来源的列名与顺序。 */
    String ENTRIES = """
        SELECT FLOOR(UNIX_TIMESTAMP(occurred_at)*1000) AS time,event_type AS type,
               robot_id,task_id,action_id,attempt,operator_name,reason,state_seq,
               reported_position AS position,reported_loaded AS loaded FROM (
        """;

    /**
     * 查询某任务的时间线：合并异常历史（source_id=1）与任务事件（source_id=0），
     * 两者按 task_id 过滤后 UNION ALL，按发生时间倒序、来源（历史优先）、编号倒序排列。
     */
    @Select(ENTRIES + INCIDENTS + """
        WHERE h.task_id=#{id} UNION ALL
        SELECT e.occurred_at,e.event_type,e.robot_id,e.task_id,c.action_id,NULL,e.event_id,0,NULL,NULL,NULL,NULL,NULL
        FROM task_event e LEFT JOIN device_command c ON e.command_id=c.command_id WHERE e.task_id=#{id}
        ) entries ORDER BY occurred_at DESC,source_id DESC,id DESC
        """)
    List<Entry> events(String id);

    /** 查询全车队最近 50 条异常历史记录（fleet_history），按编号倒序。 */
    @Select(ENTRIES + INCIDENTS + ") entries ORDER BY id DESC LIMIT 50")
    List<Entry> history();
}
