package dev.robotfleet.adapter.mqtt;

import dev.robotfleet.delivery.application.RobotSessions;
import dev.robotfleet.delivery.model.RobotState;
import dev.robotfleet.delivery.persistence.DeliveryMapper;
import dev.robotfleet.dispatch.application.DispatchService;
import dev.robotfleet.dispatch.model.Instruction;
import dev.robotfleet.review.application.ReviewService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.eclipse.paho.client.mqttv3.*;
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

@Component
@Profile("mysql & mqtt")
public class MqttGateway implements MqttCallback {
    private record Result(UUID sessionId, UUID eventId, Instruction command, String status,
                          Boolean loaded, String position) {}

    private static final Logger log = LoggerFactory.getLogger(MqttGateway.class);
    private static final String PREFIX = "fleet/local/demo/";
    private static final List<String> ROBOTS = List.of("R001", "R002");
    private final Map<String, UUID> challenges = new ConcurrentHashMap<>();
    private volatile MqttClient client;
    private final String endpoint;
    private final MqttConnectOptions options = new MqttConnectOptions();
    private final DeliveryMapper delivery;
    private final DispatchService service;
    private final RobotSessions sessions;
    private final ObjectMapper json;
    private final String gateway;
    private volatile boolean ready;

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

    @Scheduled(fixedDelay = 200)
    void deliver() {
        if (!ready || client == null || !client.isConnected()) return;
        for (var msg : delivery.due(gateway)) {
            // 领取的条件更新已提交，发布失败或进程中断留待租期届满后核对。
            if (!sessions.claim(msg, gateway)) continue;
            sendCommand(msg, System.currentTimeMillis() + 3000);
        }
    }

    @TransactionalEventListener
    public void onManualRetry(ReviewService.Retry retry) {
        sendCommand(retry.message(), retry.expiresAt());
    }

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

    private void publish(String robot, String topic, byte[] body) throws MqttException {
        client.publish(PREFIX + robot + "/" + topic, body, 1, false);
    }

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

    @Override public void connectionLost(Throwable cause) {
        ready = false;
        challenges.clear();
        log.warn("MQTT 已断开，保留任务绑定");
        for (String robot : ROBOTS) sessions.checkTimeout(robot, true);
    }

    @Override public void deliveryComplete(IMqttDeliveryToken token) {
        // PUBACK 只表示代理已接收，不更新业务命令状态。
    }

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
