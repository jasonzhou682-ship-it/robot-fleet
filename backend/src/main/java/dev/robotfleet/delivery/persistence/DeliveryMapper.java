package dev.robotfleet.delivery.persistence;

import dev.robotfleet.delivery.model.RobotState;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.springframework.context.annotation.Profile;

import java.util.List;

/**
 * 设备交付与会话核对的数据访问接口（MyBatis Mapper，仅 {@code mysql} profile 注册）。
 *
 * <p>负责 MQTT 可靠投递所需的数据：车辆与链路状态、在途进度、设备链路（robot_link）的登记与离线标记、
 * 异常历史（fleet_history）、待发消息（outbox）的到期查询与条件领取，以及设备结果收件箱（inbox）去重。
 * 表结构见 db/migration 下的 V1、V2、V3、V4 脚本。
 */
@Mapper
@Profile("mysql")
public interface DeliveryMapper {
    /**
     * 车辆链路（robot_link）的一行：记录某车在本网关下的会话快照核对结果。
     *
     * @param gatewayId 所属网关实例的 UUID（后端启动时生成，每次启动不同）
     * @param sessionId 设备会话标识
     * @param stateSeq  设备快照序号
     * @param matched   最近一次快照是否与数据库进度一致
     * @param fresh     最近一次核对是否在 3 秒内（verified_at > NOW - 3s）
     * @param offline   是否已被标记离线
     */
    record Link(String gatewayId, String sessionId, long stateSeq, boolean matched, boolean fresh, boolean offline) {}
    /**
     * 车辆当前在途进度（由有效分配、任务、当前命令和待发消息拼出）。
     *
     * @param taskId          当前任务号
     * @param assignmentId    当前分配号
     * @param currentCommand  任务当前待确认的命令号
     * @param completed       任务已确认完成的动作数
     * @param previousCommand 已完成动作（第 completed 个动作 A{completed}）对应的命令号；completed 为 0 时为 null
     * @param transport       当前命令的投递方式（MANUAL / MQTT）
     * @param attempts        当前命令待发消息已被领取的次数
     */
    record Progress(String taskId, String assignmentId, String currentCommand, int completed,
                    String previousCommand, String transport, int attempts) {}
    /**
     * 一条待发送（或人工补发）的 outbox 消息。
     *
     * @param messageId 消息号（outbox 主键）
     * @param commandId 对应命令号
     * @param robotId   目标车辆
     * @param sessionId 发送时使用的设备会话
     * @param payload   命令 JSON 文本
     */
    record Message(String messageId, String commandId, String robotId, String sessionId, String payload) {}
    /**
     * 交付层的车辆状态行（{@code GET /api/v1/dispatch/robots} 的返回项）。
     *
     * @param robotId   车辆编号
     * @param occupied  是否被占用（有有效分配）
     * @param loaded    是否载货
     * @param taskId    当前分配的任务号（无分配为 null）
     * @param commandId 当前待确认的命令号（无当前命令为 null）
     * @param transport 当前命令的投递方式
     * @param attempts  当前命令待发消息的领取次数
     * @param sessionId 设备会话标识（无链路为 null）
     * @param stateSeq  设备快照序号（无链路为 null）
     * @param verified  是否已核对且 3 秒内有快照（matched=1 且 verified_at 新鲜）
     */
    record RobotStatus(String robotId, boolean occupied, boolean loaded, String taskId, String commandId,
                       String transport, Integer attempts, String sessionId, Long stateSeq, boolean verified) {}

    /** 查询全部车辆的交付状态：车辆表左连接本网关链路、当前分配、任务、当前命令和待发消息，按车辆号排序。 */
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

    /** 读取某车的链路行；fresh 表示 verified_at 在最近 3 秒内。没有链路记录时返回 null。 */
    @Select("""
        SELECT gateway_id,session_id,state_seq,matched,verified_at > NOW(6) - INTERVAL 3 SECOND AS fresh,offline
        FROM robot_link WHERE robot_id=#{robot}
        """)
    Link link(String robot);

    /**
     * 查询某车当前在途任务的进度：有效分配 JOIN 任务 JOIN 当前命令 JOIN 待发消息。
     * previous_command 用相关子查询取第 completed 个动作（A{completed}，即刚确认完成的动作）的命令号。
     * 该车没有在途任务时返回 null。
     */
    @Select("""
        SELECT t.task_id,a.assignment_id,t.current_command,t.completed,
          (SELECT p.command_id FROM device_command p WHERE p.task_id=t.task_id
           AND p.action_id=CONCAT('A',t.completed)) AS previous_command,c.transport,o.attempts
        FROM active_assignment a JOIN transport_task t ON t.task_id=a.task_id
        JOIN device_command c ON c.command_id=t.current_command JOIN outbox o ON o.command_id=c.command_id
        WHERE a.robot_id=#{robot}
        """)
    Progress progress(String robot);

    /**
     * 写入或覆盖车辆链路：记录网关、设备会话、快照序号、核对时间（NOW）和是否匹配，
     * 同时把 offline 清零（收到新快照即视为在线）。robot_id 主键冲突时执行 ON DUPLICATE KEY UPDATE。
     */
    @Insert("""
        INSERT INTO robot_link(robot_id,gateway_id,session_id,state_seq,verified_at,matched)
        VALUES(#{robot},#{gateway},#{session},#{seq},NOW(6),#{matched})
        ON DUPLICATE KEY UPDATE gateway_id=#{gateway},session_id=#{session},state_seq=#{seq},
        verified_at=NOW(6),matched=#{matched},offline=0
        """)
    void record(String robot, String gateway, String session, long seq, boolean matched);

    /** 把本次快照里设备上报的位置、载荷以及“查无结果”的命令号记到链路行上（供界面与人工核对证据使用）。 */
    @Update("""
        UPDATE robot_link SET missing_command=#{missing},reported_position=#{state.position},
          reported_loaded=#{state.loaded} WHERE robot_id=#{state.robotId}
        """)
    void evidence(RobotState state, String missing);

    /** 把链路标记为离线且不匹配（只在尚未离线时更新），返回受影响行数：1 表示确实由在线转为离线。 */
    @Update("UPDATE robot_link SET matched=0,offline=1 WHERE robot_id=#{robot} AND offline=0")
    int disconnect(String robot);

    /**
     * 向 fleet_history 写入一条该车的异常/恢复历史（OFFLINE / CONFLICT / RECOVERED / RECONNECTED 等）。
     * 用 INSERT ... SELECT 从车辆、有效分配、任务中带出 task_id 和当前命令号；车辆空闲时任务和命令为 null。
     */
    @Insert("""
        INSERT INTO fleet_history(robot_id, task_id, command_id, event_type)
        SELECT r.robot_id,a.task_id,t.current_command,#{type}
        FROM robot r LEFT JOIN active_assignment a ON a.robot_id=r.robot_id
        LEFT JOIN transport_task t ON t.task_id=a.task_id WHERE r.robot_id=#{robot}
        """)
    void history(String robot, String type);

    /** 若该待发消息已被领取过不止一次（attempts > 1，即发生过重发），写一条 RETRY 历史（带当时的 attempts）。 */
    @Insert("""
        INSERT INTO fleet_history(robot_id,task_id,command_id,event_type,attempt)
        SELECT c.robot_id,c.task_id,c.command_id,'RETRY',o.attempts
        FROM outbox o JOIN device_command c USING(command_id)
        WHERE o.message_id=#{messageId} AND o.attempts>1
        """)
    void retry(String messageId);

    /**
     * 查询到期可发送的待发消息（最多 16 条，按下次重试时间升序）。条件：
     * 未处理、领取次数小于 4、已到下次重试时间、命令仍是 PENDING 且投递方式为 MQTT、
     * 是该任务的当前命令、链路属于本网关且已核对（matched=1）并在 3 秒内核对过、
     * 自上次领取以来设备有过新的核对快照（或从未领取）。返回项带链路当前会话号，供本次发送使用。
     */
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
    /**
     * 条件领取一条待发消息（原子占用）：把 attempts 加一、记下领取时间、把下次重试时间推后 3 秒。
     * WHERE 条件复检消息未处理、次数小于 4、到期、命令仍 PENDING 且 MQTT、设备会话与网关仍匹配且 3 秒内核对过、
     * 并且自上次领取后有新的核对快照；命中返回 1，否则 0（被并发领取或条件失效）。
     */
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

    /**
     * 写设备结果收件箱：以 (robot_id, event_id) 为主键去重（同一设备事件只处理一次），
     * command_id 唯一约束保证同一命令只被一个结果确认。正常返回 1；重复事件会因主键/唯一键冲突抛异常并回滚整个确认事务。
     */
    @Insert("""
        INSERT INTO inbox(robot_id,event_id,session_id,command_id)
        VALUES(#{robot},#{event},#{session},#{command})
        """)
    int receive(String robot, String event, String session, String command);
}
