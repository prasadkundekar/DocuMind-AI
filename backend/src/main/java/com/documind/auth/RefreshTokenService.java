package com.documind.auth;

import com.documind.config.AuthProperties;
import com.documind.user.UserEntity;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RefreshTokenService {
    private static final Logger log = LoggerFactory.getLogger(RefreshTokenService.class);
    private static final int RAW_TOKEN_BYTES = 32;

    private final SecureRandom random = new SecureRandom();
    private final RefreshTokenRepository refreshTokens;
    private final AuthProperties.Cookie cookieProperties;
    private final Clock clock;

    public RefreshTokenService(
            RefreshTokenRepository refreshTokens,
            AuthProperties authProperties,
            Clock clock) {
        this.refreshTokens = refreshTokens;
        this.cookieProperties = authProperties.cookie();
        this.clock = clock;
    }

    public record IssuedRefreshToken(String rawToken, RefreshTokenEntity entity) {}

    public record RotationResult(UserEntity user, String newRawToken) {}

    @Transactional
    public IssuedRefreshToken issueNewFamily(UserEntity user) {
        return createToken(user, UUID.randomUUID());
    }

    /**
     * Atomically rotates a refresh token within a single transaction holding a row-level
     * write lock ({@code FOR UPDATE}).
     *
     * <p>Revocation on expected authentication failures (reuse, expiry, disabled/locked account,
     * or concurrent race) runs inside this same transaction — avoiding any nested
     * {@code REQUIRES_NEW} self-deadlock on the locked row and avoiding holding two pool
     * connections. {@code noRollbackFor} ensures the revocation commits when throwing
     * {@link InvalidTokenException} or {@link AccountDisabledException}, while unexpected
     * runtime exceptions still roll back normally.
     */
    @Transactional(noRollbackFor = { InvalidTokenException.class, AccountDisabledException.class })
    public RotationResult rotate(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            throw new InvalidTokenException("Refresh token is missing.");
        }

        Instant now = clock.instant();
        String hash = hashToken(rawToken);
        RefreshTokenEntity existing = refreshTokens.findByTokenHashForUpdate(hash)
                .orElseThrow(() -> new InvalidTokenException("Refresh token is invalid."));

        if (existing.isRevoked()) {
            log.warn("Refresh token reuse detected for family {}; revoking family", existing.getFamilyId());
            refreshTokens.revokeFamily(existing.getFamilyId(), now);
            throw new InvalidTokenException("Refresh token has been revoked.");
        }

        if (existing.isExpired(now)) {
            refreshTokens.revokeFamily(existing.getFamilyId(), now);
            throw new InvalidTokenException("Refresh token has expired.");
        }

        UserEntity user = existing.getUser();
        if (!user.isActive()) {
            refreshTokens.revokeFamily(existing.getFamilyId(), now);
            throw new AccountDisabledException("Account is disabled or locked.");
        }

        IssuedRefreshToken next = createToken(user, existing.getFamilyId());
        int updated = refreshTokens.markRotated(existing.getId(), now, next.entity().getId());
        if (updated != 1) {
            log.warn("Concurrent refresh token rotation detected for family {}; revoking family", existing.getFamilyId());
            // Flush automatically clears/revokes both the existing and newly created token in this family.
            refreshTokens.revokeFamily(existing.getFamilyId(), now);
            throw new InvalidTokenException("Refresh token is no longer valid.");
        }

        return new RotationResult(user, next.rawToken());
    }

    @Transactional
    public void revokeByRawToken(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return;
        }
        String hash = hashToken(rawToken);
        refreshTokens.findByTokenHashForUpdate(hash)
                .ifPresent(token -> refreshTokens.revokeFamily(token.getFamilyId(), clock.instant()));
    }

    private IssuedRefreshToken createToken(UserEntity user, UUID familyId) {
        byte[] bytes = new byte[RAW_TOKEN_BYTES];
        random.nextBytes(bytes);
        String raw = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Instant now = clock.instant();
        Instant expiresAt = now.plus(cookieProperties.refreshTokenTtl());
        RefreshTokenEntity entity = new RefreshTokenEntity(user, hashToken(raw), familyId, expiresAt, now);
        RefreshTokenEntity saved = refreshTokens.save(entity);
        return new IssuedRefreshToken(raw, saved);
    }

    public static String hashToken(String rawToken) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest(rawToken.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashed);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is required but unavailable.", ex);
        }
    }
}
