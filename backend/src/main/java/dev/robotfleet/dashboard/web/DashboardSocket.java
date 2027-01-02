package dev.robotfleet.dashboard.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.robotfleet.dashboard.application.DashboardService;
import dev.robotfleet.dashboard.persistence.DashboardMapper.Cursor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 只推送变化游标。客户端从同一读事务刷新列表和详情，错过通知也能恢复。
 *
 * <p>仅在 {@code mysql} profile 且是 Servlet Web 应用时生效。作为 WebSocket 配置类把自身注册为
 * 路径 {@code /ws/events} 的文本 WebSocket 处理器：定时读取数据库变化游标 {@link Cursor}，
 * 发现游标变了就把它序列化成 JSON 推给所有已连接的客户端。推送内容只有游标（不推送业务数据），
 * 客户端收到后自行调用 {@code GET /api/v1/dispatch/dashboard} 重新拉取；即使漏掉一条通知，
 * 下次游标变化或降级轮询也能补上，所以推送不是可靠投递。
 */
@Configuration(proxyBeanMethods = false)
@Profile("mysql")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableWebSocket
public class DashboardSocket extends TextWebSocketHandler implements WebSocketConfigurer {
    /** 当前所有已建立连接的客户端会话集合（线程安全）。 */
    private final Set<WebSocketSession> clients = ConcurrentHashMap.newKeySet();
    /** 正在发送消息的客户端集合，保证同一个连接同一时刻只有一个虚拟线程在写，避免并发发送冲突。 */
    private final Set<WebSocketSession> sending = ConcurrentHashMap.newKeySet();
    /** 查询数据库变化游标的服务。 */
    private final DashboardService service;
    /** JSON 序列化器。 */
    private final ObjectMapper json;
    /** 上一次推送时的游标；只由定时任务线程读写，用于判断是否有变化。 */
    private Cursor previous;

    public DashboardSocket(DashboardService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
    }

    /** 注册 WebSocket 处理器：把 {@code /ws/events} 的文本消息连接交给本类处理（本类不接收客户端消息，只做推送）。 */
    @Override public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(this, "/ws/events");
    }

    /** 新客户端连接建立：加入客户端集合。 */
    @Override public void afterConnectionEstablished(WebSocketSession session) {
        clients.add(session);
    }

    /** 客户端连接关闭：从客户端集合移除。 */
    @Override public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        clients.remove(session);
    }

    /**
     * 每 250 毫秒检查一次数据库变化游标，有变化就推送给所有在线客户端。
     *
     * <p>没有客户端或游标与上次相同直接返回（不推送）。发现变化先更新 previous，再把游标序列化成
     * JSON 文本消息；每个客户端若不在发送中，就启动一个 Java 21 虚拟线程异步发送，发送完毕
     * （或发生 IO 异常、会话关闭）后在 finally 里从 sending 移除；发送失败（IOException 或会话已关）
     * 的客户端直接从 clients 移除，等它重连。因为发送是异步的，本方法不会被慢客户端阻塞。
     */
    @Scheduled(fixedDelay = 250)
    public void notifyChanges() throws IOException {
        if (clients.isEmpty()) return;
        var cursor = service.cursor();
        if (cursor.equals(previous)) return;
        previous = cursor;
        var message = new TextMessage(json.writeValueAsString(cursor));
        for (var client : clients) {
            if (!sending.add(client)) continue;
            Thread.startVirtualThread(() -> {
                try {
                    if (client.isOpen()) client.sendMessage(message);
                } catch (IOException | IllegalStateException ignored) {
                    clients.remove(client);
                } finally {
                    sending.remove(client);
                }
            });
        }
    }
}
