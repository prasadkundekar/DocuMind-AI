package com.documind.auth;

import com.documind.config.AuthProperties;
import java.time.Duration;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

@Component
public class CookieHelper {
    private final AuthProperties.Cookie properties;

    public CookieHelper(AuthProperties authProperties) {
        this.properties = authProperties.cookie();
    }

    public String cookieName() {
        return properties.name();
    }

    public ResponseCookie buildRefreshCookie(String rawToken) {
        return ResponseCookie.from(properties.name(), rawToken)
                .httpOnly(true)
                .secure(properties.secure())
                .sameSite(properties.sameSite())
                .path(properties.path())
                .maxAge(properties.refreshTokenTtl())
                .build();
    }

    public ResponseCookie clearRefreshCookie() {
        return ResponseCookie.from(properties.name(), "")
                .httpOnly(true)
                .secure(properties.secure())
                .sameSite(properties.sameSite())
                .path(properties.path())
                .maxAge(Duration.ZERO)
                .build();
    }
}

