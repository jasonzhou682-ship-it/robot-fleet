package dev.robotfleet.adapter.mqtt;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.robotfleet.delivery.application.RobotSessions;
import dev.robotfleet.delivery.model.RobotState;
import dev.robotfleet.delivery.persistence.DeliveryMapper;
import dev.robotfleet.dispatch.application.DispatchService;
import dev.robotfleet.dispatch.model.Instruction;
import dev.robotfleet.review.application.ReviewService;
import jakarta.annotation.PreDestroy;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallback;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * MQTT 设备适配网关（仅 {@code mysql & mqtt} 同时激活时注册）：调度端通过本地 MQTT 代理与两台模拟车通信。
 *
 * <p>使用 Eclipse Paho 客户端，以用户名 {@code dispatch} 连接 {@code tcp://127.0.0.1:端口}，
 * 主题前缀固定为 {@code fleet/local/demo/}，QoS 1、不保留消息。固定只与 R001、R002 两台逻辑车交互：
 * <ul>
 *   <li>每 1 秒 {@link #poll()}：维持连接与订阅（/state、/result），检查链路超时，向每辆车的 /control
 *       发布带随机挑战号 nonce 的状态查询（自动重试耗尽的命令会附带 lookup，让设备回查该命令的结果）；</li>
 *   <li>每 200 毫秒 {@link #deliver()}：取到期的待发消息（outbox），条件领取后发布到 /command；</li>
 *   <li>收到 /state 快照：校验挑战号匹配后交给 {@link RobotSessions#verify} 核对链路；</li>
 *   <li>收到 /result 结果：校验主题、状态和载荷/位置证据后交给 {@link DispatchService#receive} 推进任务；</li>
 *   <li>人工补发：{@link #onManualRetry} 在 {@code ReviewService} 事务提交后发布原消息。</li>
 * </ul>
 */
@Component
@Profile("mysql & mqtt")
public class MqttGateway implements MqttCallback {
    /**
     * 设备在 /result 主题回报的动作结果体。
     *
     * @param sessionId 设备会话标识（须与链路行一致）
     * @param eventId   设备侧事件唯一号，用作收件箱去重键
     * @param command   已完成的命令（指令标识）
     * @param status    结果状态，仅 {@code SUCCEEDED} 才被采纳
     * @param loaded    动作完成后的载货状态（参与证据校验）
     * @param position  动作完成后的位置（参与证据校验）
     */
    private record Result(UUID sessionId, UUID eventId, Instruction command, String status,
                          Boolean loaded, String position) {}

    /** 日志。 */
    private static final Logger log = LoggerFactory.getLogger(MqttGateway.class);
    /** MQTT 主题统一前缀。 */
    private static final String PREFIX = "fleet/local/demo/";
    /** 固定的两辆逻辑模拟车。 */
    private static final List<String> ROBOTS = List.of("R001", "R002");
    /** 每辆车最近一次状态查询的挑战号 nonce；只有携带当前 nonce 的 /state 回复才会被处理。 */
    private final Map<String, UUID> challenges = new ConcurrentHashMap<>();
    /** Paho 客户端；未就绪或断链时为 null 或旧实例，由 poll() 重建。 */
    private volatile MqttClient client;
    /** 代理地址 tcp://127.0.0.1:port。 */
    private final String endpoint;
    /** 连接参数（MQTT 3.1.1、cleanSession、dispatch 账号、心跳 5 秒、连接超时 2 秒）。 */
    private final MqttConnectOptions options = new MqttConnectOptions();
    /** 交付数据访问（到期消息查询）。 */
    private final DeliveryMapper delivery;
    /** 派单服务（提供网关标识、接收设备结果）。 */
    private final DispatchService service;
    /** 会话与链路核对服务。 */
    private final RobotSessions sessions;
    /** JSON 序列化/反序列化。 */
    private final ObjectMapper json;
    /** 本后端实例的网关 UUID（与 robot_link.gateway_id 对应）。 */
    private final String gateway;
    /** 连接并订阅是否已就绪（volatile 保证 MQTT 回调线程可见）。 */
    private volatile boolean ready;

    /**
     * @param delivery 交付数据访问
     * @param service  派单服务
     * @param sessions 会话核对服务
     * @param json     JSON 工具
     * @param password MQTT 密码，来自环境变量 {@code FLEET_MQTT_PASSWORD}
     * @param port     代理端口，配置项 {@code fleet.mqtt.port}，默认 18883
     */
    public MqttGateway(DeliveryMapper delivery, DispatchService service, RobotSessions sessions, ObjectMapper json,
                       @Value("${FLEET_MQTT_PASSWORD}") String password,
                       @Value("${fleet.mqtt.port:18883}") int port) {
        this.delivery = delivery;
        this.service = service;
        this.gateway = service.gateway();
        this.sessions = sessions;
        this.json = json;
        endpoint = "tcp://127.0.0.1:" + port;
        options.setMqttVersion(MqttConnectOptions.MQTT_VERSION_3_1_1);
        options.setCleanSession(true);
        options.setUserName("dispatch");
        options.setPassword(password.toCharArray());
        options.setKeepAliveInterval(5);
        options.setConnectionTimeout(2);
    }

    /**
     * 每秒执行一次：保证连接和订阅就绪，检查每辆车的链路超时，并向每辆车发一次状态查询。
     *
     * <p>未连接或尚未就绪时先做重连：标记未就绪、清空挑战号、对每辆车做一次超时检查（判离线），
     * 关闭旧客户端后新建客户端并连接、分别订阅每辆车的 /state 和 /result（QoS 1），成功后标记就绪。
     * 连接正常时，对每辆车先检查超时，再生成新的随机 nonce 存入 challenges，并向 /control 发布
     * {"nonce": ...}；若该车当前命令已领取 >= 4 次且投递方式为 MQTT（自动重试已耗尽），
     * 查询体里额外带 "lookup": 当前命令号，要求设备回查该命令的结果。
     * 任何异常只记警告，下一轮继续重试。
     */
    @Scheduled(fixedDelay = 1000)
    void poll() {
        try {
            if (client == null || !client.isConnected() || !ready) {
                ready = false;
                challenges.clear();
                for (String robot : ROBOTS) sessions.checkTimeout(robot, false);
                // 断链后丢弃旧客户端，避免复用仍在清理的发送线程。
                if (client != null) client.close(true);
                client = new MqttClient(endpoint, "dispatch", new MemoryPersistence());
                client.setCallback(this);
                client.setTimeToWait(3000);
                client.connect(options);
                for (String robot : ROBOTS) {
                    client.subscribe(PREFIX + robot + "/state", 1);
                    client.subscribe(PREFIX + robot + "/result", 1);
                }
                ready = true;
                log.info("MQTT 订阅就绪，等待双车快照");
            }
            for (String robot : ROBOTS) {
                sessions.checkTimeout(robot, false);
                UUID nonce = UUID.randomUUID();
                challenges.put(robot, nonce);
                var query = json.createObjectNode().put("nonce", nonce.toString());
                var progress = delivery.progress(robot);
                if (progress != null && progress.attempts() >= 4 && "MQTT".equals(progress.transport()))
                    query.put("lookup", progress.currentCommand());
                publish(robot, "control", json.writeValueAsBytes(query));
            }
        } catch (Exception e) {
            log.warn("MQTT 连接或快照请求失败，将重试：{}", e.getMessage());
        }
    }

    /**
     * 每 200 毫秒执行一次：取到期的待发消息，逐条条件领取后发布到设备的 /command 主题。
     *
     * <p>未就绪或未连接直接返回。{@code delivery.due(gateway)} 最多返回 16 条到期消息；
     * 对每条消息先调用 {@code sessions.claim(...)} 做条件领取（事务内把 attempts 加一并推进重试时间），
     * 领取失败（被并发领走或条件已失效）就跳过；领取成功才发送，本次有效期 3 秒。
     */
    @Scheduled(fixedDelay = 200)
    void deliver() {
        if (!ready || client == null || !client.isConnected()) return;
        for (var msg : delivery.due(gateway)) {
            // 领取的条件更新已提交，发布失败或进程中断留待租期届满后核对。
            if (!sessions.claim(msg, gateway)) continue;
            sendCommand(msg, System.currentTimeMillis() + 3000);
        }
    }

    /**
     * 人工核对补发的事件监听：{@code ReviewService.retry} 事务成功提交后（@TransactionalEventListener 默认时机）触发，
     * 把原消息（原 messageId、原 commandId，不新建命令和分配）发布一次，有效期使用事件里给定的时间。
     *
     * @param retry 补发事件（含原消息和过期时刻）
     */
    @TransactionalEventListener
    public void onManualRetry(ReviewService.Retry retry) {
        sendCommand(retry.message(), retry.expiresAt());
    }

    /**
     * 把一条待发消息发布到对应车辆的 /command 主题：消息体 JSON 包含本次使用的会话号 sessionId、
     * 消息号 messageId、有效期 expiresAt（毫秒时间戳）以及命令对象 command。
     * 发送失败只记警告，outbox 里的待发记录保留，等下一轮或租期届满后核对重试。
     *
     * @param msg       待发消息（带要使用的设备会话）
     * @param expiresAt 本次投递的有效期（毫秒时间戳）
     */
    private void sendCommand(DeliveryMapper.Message msg, long expiresAt) {
        try {
            var body = json.createObjectNode().put("sessionId", msg.sessionId())
                    .put("messageId", msg.messageId()).put("expiresAt", expiresAt);
            body.set("command", json.readTree(msg.payload()));
            publish(msg.robotId(), "command", json.writeValueAsBytes(body));
        } catch (Exception e) {
            log.warn("命令 {} 投递失败，保留待发记录：{}", msg.commandId(), e.getMessage());
        }
    }

    /** 发布到 {@code fleet/local/demo/{robot}/{topic}}，QoS 1、不保留，消息体为字节数组。 */
    private void publish(String robot, String topic, byte[] body) throws MqttException {
        client.publish(PREFIX + robot + "/" + topic, body, 1, false);
    }

    /**
     * MQTT 消息到达回调（Paho 客户端线程调用）。未就绪、保留消息或超过 8KB 的载荷直接忽略。
     *
     * <p>主题以 {@code /state} 结尾：解析为 {@link RobotState}；要求主题中的车辆与上报 robotId 一致、
     * nonce 非空并且正是该车当前挑战号（{@code challenges.remove(robotId, nonce)} 成功表示匹配且一次性消费），
     * 才交给 {@code sessions.verify(s)} 核对。其他主题按 {@code /result} 处理：解析为 {@link Result}；
     * 要求带命令、主题与命令里的 robotId 一致、状态为 {@code SUCCEEDED}、且载荷/位置证据符合该动作
     * （{@code RobotSessions.evidence}），才交给 {@code service.receive(...)} 推进任务（由它做收件箱去重与进度校验）。
     * 任何解析或处理异常都只记警告“未采纳”，不影响后续消息。
     */
    @Override public void messageArrived(String topic, MqttMessage message) {
        if (!ready || message.isRetained() || message.getPayload().length > 8192) return;
        try {
            if (topic.endsWith("/state")) {
                RobotState s = json.readValue(message.getPayload(), RobotState.class);
                if (topic.equals(PREFIX + s.robotId() + "/state") && s.nonce() != null
                        && challenges.remove(s.robotId(), s.nonce())) sessions.verify(s);
            } else {
                Result r = json.readValue(message.getPayload(), Result.class);
                if (r.command() != null && topic.equals(PREFIX + r.command().robotId() + "/result")
                        && "SUCCEEDED".equals(r.status())
                        && RobotSessions.evidence(r.command().actionId(), r.loaded(), r.position()))
                    service.receive(r.command(), r.sessionId(), r.eventId());
            }
        } catch (Exception e) {
            log.warn("未采纳 {} 回报：{}", topic, e.getClass().getSimpleName());
        }
    }

    /**
     * 连接丢失回调：立即标记未就绪、清空所有挑战号，记录警告“保留任务绑定”，
     * 并对两辆车执行 {@code sessions.checkTimeout(robot, true)}，立即把链路判为离线。
     * 不会解除任务绑定或清空进度，等重连后靠新快照重新核对恢复。
     */
    @Override public void connectionLost(Throwable cause) {
        ready = false;
        challenges.clear();
        log.warn("MQTT 已断开，保留任务绑定");
        for (String robot : ROBOTS) sessions.checkTimeout(robot, true);
    }

    /** Paho 发布完成回调。 */
    @Override public void deliveryComplete(IMqttDeliveryToken token) {
        // PUBACK 只表示代理已接收，不更新业务命令状态。
    }

    /** Bean 销毁（应用关闭）时调用：标记未就绪，断开连接（最多等 500 毫秒）并关闭客户端释放资源。 */
    @PreDestroy void close() throws MqttException {
        ready = false;
        if (client == null) return;
        try {
            if (client.isConnected()) client.disconnect(500);
        } finally {
            client.close();
        }
    }
}
