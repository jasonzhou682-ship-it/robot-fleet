package dev.robotfleet.review.persistence;

import dev.robotfleet.delivery.persistence.DeliveryMapper;
import dev.robotfleet.dispatch.persistence.DispatchMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.springframework.context.annotation.Profile;

/**
 * 人工复核补发的数据访问接口（MyBatis Mapper，仅 {@code mysql} profile 注册）。
 *
 * <p>提供四件事：查询当前命令的设备证据并判定是否允许补发（{@link #evidence}）、
 * 条件占用一次重试次数（{@link #claim}）、写人工核对审计记录（{@link #audit}）、
 * 以及取出要重新发送的待发消息内容（{@link #message}）。
 */
@Mapper
@Profile("mysql")
public interface ReviewMapper {
    /**
     * 人工补发的设备证据与资格判定结果。
     *
     * @param commandId 当前待确认命令号
     * @param robotId   绑定车辆编号
     * @param attempts  待发消息当前已尝试投递次数
     * @param sessionId 设备链路当前会话号
     * @param stateSeq  设备链路状态序号（最近一次快照的序号）
     * @param position  设备上报位置
     * @param loaded    设备上报载货状态
     * @param checkedAt 链路最近一次核对时间（毫秒时间戳）
     * @param eligible  是否满足所有补发前提条件（true 才允许补发）
     */
    record Evidence(String commandId, String robotId, int attempts, String sessionId, Long stateSeq,
                    String position, Boolean loaded, Long checkedAt, boolean eligible) {}

    // 最后一次投递的有效期结束后，必须再收到独立的设备查询结果。
    /**
     * 查询某任务当前在途命令的证据并计算 eligible。
     *
     * <p>查询从任务出发，依次关联：当前命令（command_id = task.current_command 且属于该任务）、
     * 与命令三方一致的有效分配、车辆、该命令的 outbox 待发消息、以及本网关（#{gateway}）的链路记录（可能为 null）。
     * 基本过滤条件：任务 RUNNING、命令 PENDING、投递方式 MQTT、outbox 尚未处理（processed_at 为 null）、
     * 已尝试次数 attempts &gt;= 4。
     *
     * <p>{@code eligible} 要求以下条件全部成立（COALESCE 使链路缺失等 NULL 情况判为 0）：
     * <ul>
     *   <li>链路已核对（matched=1）且未判离线（NOT offline）；</li>
     *   <li>链路记录的 missing_command 正是当前命令号（设备查询结果里明确“缺这条命令”）；</li>
     *   <li>链路最近一次验证时间 {@code verified_at} 不早于 outbox 的下一次重试时间 {@code next_retry_at}
     *       （即设备快照是在最后一次投递之后得到的独立结果），且距今不超过 3 秒（证据新鲜）；</li>
     *   <li>车辆在线、已占用，车辆载货状态与设备上报载货状态一致，且等于按任务进度应有的状态（completed &gt;= 2 时应载货）；</li>
     *   <li>命令的动作号等于下一个应做动作 {@code CONCAT('A', completed+1)}。</li>
     * </ul>
     *
     * @param task    任务号
     * @param gateway 本后端实例的网关 UUID
     * @return 证据；不满足基本过滤条件时返回 null
     */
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

    /**
     * 条件占用一次重试机会：把 outbox 的 attempts 加一、刷新 claimed_at、把 next_retry_at 设为 3 秒后。
     * 仅当消息未处理、attempts 仍等于证据里看到的旧值、attempts &gt;= 4、且 next_retry_at 已到期（&lt;= NOW）时生效；
     * 返回 1 表示占用成功，0 表示条件不满足或被并发修改。
     */
    @Update("""
        UPDATE outbox SET attempts=attempts+1, claimed_at=NOW(6), next_retry_at=NOW(6)+INTERVAL 3 SECOND
        WHERE command_id=#{commandId} AND processed_at IS NULL AND attempts=#{attempts}
          AND attempts>=4 AND next_retry_at<=NOW(6)
        """)
    int claim(Evidence evidence);

    /**
     * 写入人工核对审计记录（fleet_history，事件类型 MANUAL_RETRY）：记录车辆、任务、命令、本次补发对应的尝试序号
     * （attempts + 1）、操作人、原因、设备会话号、状态序号、设备上报位置与载货状态、任务版本；返回受影响行数。
     */
    @Insert("""
        INSERT INTO fleet_history(robot_id,task_id,command_id,event_type,attempt,
            operator_name,reason,session_id,state_seq,reported_position,reported_loaded,task_version)
        VALUES(#{proof.robotId},#{task.taskId},#{proof.commandId},'MANUAL_RETRY',#{proof.attempts}+1,
            #{operator},#{reason},#{proof.sessionId},#{proof.stateSeq},#{proof.position},#{proof.loaded},#{task.version})
        """)
    int audit(DispatchMapper.Task task, Evidence proof, String operator, String reason);

    /**
     * 按证据里的命令号取出要重新发送的待发消息：消息号、命令号、outbox 中的 JSON 载荷（转成字符串），
     * 车辆号与会话号直接取证据中的值，组装成网关投递用的 {@link DeliveryMapper.Message}。
     */
    @Select("""
        SELECT message_id,command_id,#{robotId} robot_id,#{sessionId} session_id,CAST(payload AS CHAR) payload
        FROM outbox WHERE command_id=#{commandId}
        """)
    DeliveryMapper.Message message(Evidence evidence);
}
