package dev.robotfleet.review.application;

import dev.robotfleet.delivery.persistence.DeliveryMapper;
import dev.robotfleet.dispatch.application.DispatchService;
import dev.robotfleet.dispatch.persistence.DispatchMapper;
import dev.robotfleet.review.persistence.ReviewMapper;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.NOT_FOUND;

/**
 * MQTT 模式下的人工复核补发服务（仅 {@code mysql & mqtt} 两个 profile 同时激活时注册）。
 *
 * <p>用途：当某条命令已投递 4 次及以上仍未收到设备结果（outbox.attempts &gt;= 4），操作人先核对设备
 * 当前状态，再通过本服务人工批准“再补发一次”同一命令。补发不改变任务状态、有效分配或命令号：
 * 本服务在事务内把待发消息的 attempts 加一、把 next_retry_at 推后 3 秒（此后 deliver() 因 attempts &lt; 4
 * 不再自动领取它），并发布 {@link Retry} 事件；事务提交后由 {@code MqttGateway} 的事件监听器把同一条
 * 待发消息直接发布到 /command。设备的执行结果仍按原有收件箱（inbox）/回报路径处理，
 * 不会跳过 {@code DispatchService.receive} 的校验。
 */
@Service
@Profile("mysql & mqtt")
public class ReviewService {
    /**
     * 人工补发请求体（由操作人在前端填写）。
     *
     * @param commandId 页面上看到的当前命令号，用于确认操作针对的是同一条在途命令
     * @param sessionId 页面上看到的设备会话号，用于确认设备自那次失败投递后没有换过会话
     * @param attempts  页面上看到的待发消息已尝试次数，用于乐观校验（期间若网关又试过一次则拒绝）
     * @param operator  操作人姓名（必填，去空白后不超过 40 字）
     * @param reason    核对原因（必填，去空白后不超过 240 字）
     */
    public record Request(UUID commandId, UUID sessionId, int attempts, String operator, String reason) {}
    /**
     * 补发事件载荷：事务提交后由监听方（MQTT 网关）直接把这条待发消息发布到 /command 主题。
     *
     * @param message   待发消息（消息号、命令号、车辆号、会话号、JSON 载荷）
     * @param expiresAt 本次投递的截止时间戳（毫秒），为当前时间 + 3000 毫秒，随消息写入 /command 载荷的
     *                  expiresAt 字段；设备（模拟车）收到命令时若当前时间已超过该时刻就丢弃不执行
     */
    public record Retry(DeliveryMapper.Message message, long expiresAt) {}

    /** 派单数据访问（锁任务、查分配、锁车辆用）。 */
    private final DispatchMapper db;
    /** 复核数据访问（证据查询、占用重试次数、写审计记录、取消息用）。 */
    private final ReviewMapper reviews;
    /** 派单服务（仅用来取本实例的网关 UUID）。 */
    private final DispatchService service;
    /** Spring 事件发布器：发布 {@link Retry} 事件，事务提交后才触发网关补发。 */
    private final ApplicationEventPublisher publisher;

    public ReviewService(DispatchMapper db, ReviewMapper reviews, DispatchService service, ApplicationEventPublisher publisher) {
        this.db = db;
        this.reviews = reviews;
        this.service = service;
        this.publisher = publisher;
    }

    /**
     * 人工复核后批准补发一次：校验操作输入和设备证据，占用一次重试机会，写审计记录，并发布补发事件。
     *
     * <p>在一个 READ COMMITTED 事务内按与派单相同的顺序加锁（先任务、后车辆）：
     * <ol>
     *   <li>校验请求参数：commandId、sessionId 非空，attempts &gt;= 4，operator 非空且不超过 40 字，
     *       reason 非空且不超过 240 字，否则 400“请填写操作人、核对原因和命令信息”。</li>
     *   <li>{@code db.lockTask} 锁任务，不存在 404；取有效分配，若没有分配或请求的 commandId
     *       不是任务当前命令号，说明页面已过期，409“任务已变化”。</li>
     *   <li>{@code db.lockRobot} 锁住该任务绑定的车辆行，与确认回报路径互斥。</li>
     *   <li>{@code reviews.evidence(taskId, gateway)} 查出当前命令的待发消息、链路快照及“是否满足补发条件”
     *       的综合判定 eligible。若查不到、不满足条件、attempts 与页面不一致、sessionId 与证据不一致，
     *       或 {@code reviews.claim} 条件更新没占用成功（期间被别人改动或尚未到下次重试时间），
     *       一律 409“设备证据不足或该次补发已处理”。</li>
     *   <li>{@code reviews.audit} 向 fleet_history 写入一条 MANUAL_RETRY 审计记录（操作人、原因、会话号、
     *       状态序号、设备上报位置/载荷、任务版本），必须恰好写 1 行，否则抛 IllegalStateException 回滚。</li>
     *   <li>发布 {@link Retry} 事件（Spring 事务事件监听器在事务提交后才处理），有效期到当前时间 + 3 秒。</li>
     * </ol>
     *
     * @param id      任务号
     * @param request 操作人提交的补发请求
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void retry(UUID id, Request request) {
        if (request.commandId() == null || request.sessionId() == null || request.attempts() < 4
                || request.operator() == null || request.operator().isBlank() || request.operator().length() > 40
                || request.reason() == null || request.reason().isBlank() || request.reason().length() > 240)
            throw new ResponseStatusException(BAD_REQUEST, "请填写操作人、核对原因和命令信息");
        var task = db.lockTask(id.toString());
        if (task == null) throw new ResponseStatusException(NOT_FOUND);
        var binding = db.binding(task.taskId());
        if (binding == null || !request.commandId().toString().equals(task.currentCommand()))
            throw new ResponseStatusException(CONFLICT, "任务已变化");
        db.lockRobot(binding.robotId());
        var proof = reviews.evidence(task.taskId(), service.gateway());
        if (proof == null || !proof.eligible() || proof.attempts() != request.attempts()
                || !request.sessionId().toString().equals(proof.sessionId()) || reviews.claim(proof) != 1)
            throw new ResponseStatusException(CONFLICT, "设备证据不足或该次补发已处理");
        if (reviews.audit(task, proof, request.operator().strip(), request.reason().strip()) != 1)
            throw new IllegalStateException("核对记录写入失败");
        // 不改变订单状态、绑定或命令号。提交后才可发送，结果仍走原有收件箱。
        publisher.publishEvent(new Retry(reviews.message(proof), System.currentTimeMillis() + 3000));
    }
}
