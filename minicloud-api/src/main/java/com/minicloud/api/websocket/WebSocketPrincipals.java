package com.minicloud.api.websocket;

import com.minicloud.api.auth.UserPrincipal;
import org.springframework.security.core.Authentication;
import org.springframework.web.socket.WebSocketSession;

import java.util.Optional;

/**
 * The /ws-events/** handshakes go through the same security chain as the REST API, so a
 * session exists only for an authenticated caller. This reads who that caller is.
 */
final class WebSocketPrincipals {

    private WebSocketPrincipals() {
    }

    static Optional<UserPrincipal> of(WebSocketSession session) {
        if (session.getPrincipal() instanceof Authentication authentication
                && authentication.getPrincipal() instanceof UserPrincipal principal) {
            return Optional.of(principal);
        }
        return Optional.empty();
    }
}
