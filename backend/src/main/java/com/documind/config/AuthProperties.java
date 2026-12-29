package com.documind.config;

import java.time.Duration;
import java.util.Base64;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Typed authentication configuration bound from {@code documind.auth.*}. */
@ConfigurationProperties(prefix = "documind.auth")
public record AuthProperties(Jwt jwt, Cookie cookie, List<String> allowedOrigins) {
    public AuthProperties {
        if (jwt == null) {
            throw new IllegalStateException("documind.auth.jwt must be configured.");
        }
        if (cookie == null) {
            throw new IllegalStateException("documind.auth.cookie must be configured.");
        }
        allowedOrigins = allowedOrigins == null ? List.of() : List.copyOf(allowedOrigins);
    }

    public record Jwt(
            String secret,
            String issuer,
            String audience,
            Duration accessTokenTtl,
            Duration clockSkew) {

        public Jwt {
            if (issuer == null || issuer.isBlank()) {
                throw new IllegalStateException("documind.auth.jwt.issuer must not be blank.");
            }
            if (audience == null || audience.isBlank()) {
                throw new IllegalStateException("documind.auth.jwt.audience must not be blank.");
            }
            if (accessTokenTtl == null || accessTokenTtl.isZero() || accessTokenTtl.isNegative()) {
                throw new IllegalStateException("documind.auth.jwt.access-token-ttl must be positive.");
            }
            if (clockSkew == null || clockSkew.isNegative()) {
                throw new IllegalStateException("documind.auth.jwt.clock-skew must be zero or positive.");
            }
        }

        public byte[] decodedSecret() {
            if (secret == null || secret.isBlank()) {
                throw new IllegalStateException("JWT_SECRET must be configured as a Base64-encoded 256-bit (or longer) key.");
            }
            byte[] decoded;
            try {
                decoded = Base64.getDecoder().decode(secret.trim());
            } catch (IllegalArgumentException ex) {
                throw new IllegalStateException("JWT_SECRET must be valid Base64.", ex);
            }
            if (decoded.length < 32) {
                throw new IllegalStateException(
                        "JWT_SECRET must decode to at least 32 bytes (256 bits) for HS256; got " + decoded.length + " bytes.");
            }
            return decoded;
        }
    }

    public record Cookie(
            String name,
            String path,
            boolean secure,
            String sameSite,
            Duration refreshTokenTtl) {

        public Cookie {
            if (name == null || name.isBlank()) {
                throw new IllegalStateException("documind.auth.cookie.name must not be blank.");
            }
            if (path == null || !path.startsWith("/")) {
                throw new IllegalStateException("documind.auth.cookie.path must start with '/'.");
            }
            if (sameSite == null || sameSite.isBlank()) {
                throw new IllegalStateException("documind.auth.cookie.same-site must not be blank.");
            }
            if (refreshTokenTtl == null || refreshTokenTtl.isZero() || refreshTokenTtl.isNegative()) {
                throw new IllegalStateException("documind.auth.cookie.refresh-token-ttl must be positive.");
            }
        }
    }
}
