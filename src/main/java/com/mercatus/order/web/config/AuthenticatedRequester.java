package com.mercatus.order.web.config;

import com.mercatus.order.application.order.port.in.Requester;
import java.util.Set;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;

public final class AuthenticatedRequester {

    private static final Set<String> PRIVILEGED_AUTHORITIES = Set.of("ROLE_OPERATOR", "ROLE_SERVICE");

    private AuthenticatedRequester() {
    }

    public static Requester of(Authentication authentication) {
        boolean privileged = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch(PRIVILEGED_AUTHORITIES::contains);
        return new Requester(authentication.getName(), privileged);
    }
}
