package dev.robotfleet.dashboard.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.robotfleet.dashboard.application.DashboardService;
import dev.robotfleet.dashboard.persistence.DashboardMapper.Cursor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.socket.*;
import org.springframework.web.socket.config.annotation.*;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** 只推送变化游标。客户端从同一读事务刷新列表和详情，错过通知也能恢复。 */
@Configuration(proxyBeanMethods = false)
@Profile("mysql")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableWebSocket
public class DashboardSocket extends TextWebSocketHandler implements WebSocketConfigurer {
    private final Set<WebSocketSession> clients = ConcurrentHashMap.newKeySet();
    private final Set<WebSocketSession> sending = ConcurrentHashMap.newKeySet();
    private final DashboardService service;
    private final ObjectMapper json;
    private Cursor previous;

    public DashboardSocket(DashboardService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
    }

    @Override public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(this, "/ws/events");
    }

    @Override public void afterConnectionEstablished(WebSocketSession session) {
        clients.add(session);
    }

    @Override public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        clients.remove(session);
    }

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
