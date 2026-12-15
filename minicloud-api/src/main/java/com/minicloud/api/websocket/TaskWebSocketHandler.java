package com.minicloud.api.websocket;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.minicloud.api.auth.UserPrincipal;
import com.minicloud.api.domain.Task;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Streams background-task updates to logged-in clients. Each client receives only the
 * tasks of its own account; tasks that belong to no account go to administrators only.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TaskWebSocketHandler extends TextWebSocketHandler {

    private final ObjectMapper objectMapper;
    private final Map<WebSocketSession, UserPrincipal> sessions = new ConcurrentHashMap<>();

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        Optional<UserPrincipal> principal = WebSocketPrincipals.of(session);
        if (principal.isEmpty()) {
            // Only reachable if the security chain is misconfigured; never stream anonymously.
            session.close(CloseStatus.POLICY_VIOLATION.withReason("Authentication required"));
            return;
        }
        sessions.put(session, principal.get());
        log.info("Task WebSocket client connected: {} for account {} (Total: {})",
                session.getId(), principal.get().getAccountId(), sessions.size());
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        sessions.remove(session);
        log.info("Task WebSocket client disconnected: {} (Total: {})", session.getId(), sessions.size());
    }

    @EventListener
    public void handleTaskUpdateEvent(Task task) {
        broadcast(task);
    }

    public void broadcast(Task task) {
        if (sessions.isEmpty()) {
            return;
        }

        String json;
        try {
            json = objectMapper.writeValueAsString(task);
        } catch (Exception e) {
            log.error("Failed to serialize task info", e);
            return;
        }

        TextMessage message = new TextMessage(json);
        sessions.forEach((session, principal) -> {
            if (!canSee(principal, task)) {
                return;
            }
            try {
                if (session.isOpen()) {
                    synchronized (session) {
                        session.sendMessage(message);
                    }
                }
            } catch (Exception e) {
                log.error("Failed to send task update to session {}: {}", session.getId(), e.getMessage());
            }
        });
    }

    /** A task is visible to callers of the same account; account-less tasks only to administrators. */
    static boolean canSee(UserPrincipal principal, Task task) {
        if (task.getAccountId() == null) {
            return "ADMIN".equalsIgnoreCase(principal.getRole());
        }
        return Objects.equals(task.getAccountId(), principal.getAccountId());
    }
}
