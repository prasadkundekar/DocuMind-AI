package com.documind.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.documind.config.AuthProperties;
import com.documind.config.JwtConfig;
import com.documind.user.UserEntity;
import com.documind.user.UserRole;
import com.documind.user.UserStatus;
import java.lang.reflect.Field;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import com.nimbusds.jose.jwk.source.ImmutableSecret;

class JwtServiceTest {
    private static final Instant NOW = Instant.parse("2026-12-29T10:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private static AuthProperties propsWithSecret(String base64Secret) {
        return new AuthProperties(
                new AuthProperties.Jwt(base64Secret, "documind-api", "documind-web", Duration.ofMinutes(15), Duration.ofSeconds(30)),
                new AuthProperties.Cookie("documind_refresh", "/api/v1/auth", true, "Lax", Duration.ofDays(7)),
                List.of("http://127.0.0.1:5173"));
    }

    private static String randomSecret(int bytes) {
        byte[] buf = new byte[bytes];
        new SecureRandom().nextBytes(buf);
        return Base64.getEncoder().encodeToString(buf);
    }

    private static UserEntity userWithId(UUID id, UserRole role) throws Exception {
        UserEntity user = new UserEntity("alice@example.com", "$2a$12$hash", "Alice", role, UserStatus.ACTIVE, NOW);
        Field field = UserEntity.class.getDeclaredField("id");
        field.setAccessible(true);
        field.set(user, id);
        return user;
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "not-valid-base64!!!"})
    void rejectsMissingOrInvalidBase64Secret(String secret) {
        AuthProperties props = propsWithSecret(secret);
        assertThatThrownBy(() -> props.jwt().decodedSecret()).isInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 16, 31})
    void rejectsSecretShorterThan256Bits(int bytes) {
        AuthProperties props = propsWithSecret(randomSecret(bytes));
        assertThatThrownBy(() -> props.jwt().decodedSecret())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("32 bytes");
    }

    @Test
    void validatesIssuerAudienceTtlClockSkewAndCookieSettings() {
        String validSecret = randomSecret(32);
        var validCookie = new AuthProperties.Cookie("documind_refresh", "/api/v1/auth", true, "Lax", Duration.ofDays(7));

        assertThatThrownBy(() -> new AuthProperties.Jwt(validSecret, " ", "aud", Duration.ofMinutes(15), Duration.ofSeconds(30)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new AuthProperties.Jwt(validSecret, "iss", "", Duration.ofMinutes(15), Duration.ofSeconds(30)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new AuthProperties.Jwt(validSecret, "iss", "aud", Duration.ZERO, Duration.ofSeconds(30)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new AuthProperties.Jwt(validSecret, "iss", "aud", Duration.ofMinutes(15), Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new AuthProperties.Cookie("n", "relative-path", true, "Lax", Duration.ofDays(7)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new AuthProperties.Cookie("n", "/api/v1/auth", true, "Lax", Duration.ZERO))
                .isInstanceOf(IllegalStateException.class);
        assertThat(new AuthProperties(
                new AuthProperties.Jwt(validSecret, "iss", "aud", Duration.ofMinutes(15), Duration.ZERO),
                validCookie,
                List.of()).allowedOrigins()).isEmpty();
    }

    @Test
    void issuesAndValidatesHs256AccessTokenWithExpectedClaims() throws Exception {
        AuthProperties props = propsWithSecret(randomSecret(32));
        SecretKey key = new SecretKeySpec(props.jwt().decodedSecret(), "HmacSHA256");
        JwtEncoder encoder = new NimbusJwtEncoder(new ImmutableSecret<>(key));
        // Validate against the same FIXED_CLOCK used to issue the token so this test is deterministic.
        JwtTimestampValidator timestampValidator = new JwtTimestampValidator(props.jwt().clockSkew());
        timestampValidator.setClock(FIXED_CLOCK);
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(key)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                timestampValidator, new JwtIssuerValidator(props.jwt().issuer())));
        JwtService service = new JwtService(encoder, props, FIXED_CLOCK);

        UUID userId = UUID.randomUUID();
        String token = service.issueAccessToken(userWithId(userId, UserRole.USER));
        Jwt decoded = decoder.decode(token);

        assertThat(decoded.getSubject()).isEqualTo(userId.toString());
        assertThat(decoded.getClaimAsString("iss")).isEqualTo("documind-api");
        assertThat(decoded.getAudience()).containsExactly("documind-web");
        assertThat(decoded.getClaimAsString("role")).isEqualTo("USER");
        assertThat(decoded.getId()).isNotBlank();
        assertThat(decoded.getIssuedAt()).isEqualTo(NOW);
        assertThat(decoded.getExpiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(15)));
    }

    @Test
    void rejectsExpiredToken() throws Exception {
        AuthProperties props = propsWithSecret(randomSecret(32));
        SecretKey key = new SecretKeySpec(props.jwt().decodedSecret(), "HmacSHA256");
        JwtEncoder encoder = new NimbusJwtEncoder(new ImmutableSecret<>(key));
        JwtDecoder decoder = invokeDecoder(new JwtConfig(), key, props);

        Clock pastClock = Clock.fixed(Instant.now().minus(Duration.ofMinutes(20)), ZoneOffset.UTC);
        JwtService pastService = new JwtService(encoder, props, pastClock);
        String expired = pastService.issueAccessToken(userWithId(UUID.randomUUID(), UserRole.USER));

        assertThatThrownBy(() -> decoder.decode(expired)).isInstanceOf(JwtException.class);
    }

    @Test
    void rejectsTamperedOrWrongKeyToken() throws Exception {
        AuthProperties props = propsWithSecret(randomSecret(32));
        SecretKey key = new SecretKeySpec(props.jwt().decodedSecret(), "HmacSHA256");
        SecretKey otherKey = new SecretKeySpec(Base64.getDecoder().decode(randomSecret(32)), "HmacSHA256");
        JwtDecoder decoder = invokeDecoder(new JwtConfig(), key, props);

        JwtEncoder otherEncoder = new NimbusJwtEncoder(new ImmutableSecret<>(otherKey));
        JwtService otherService = new JwtService(otherEncoder, props, Clock.systemUTC());
        String forged = otherService.issueAccessToken(userWithId(UUID.randomUUID(), UserRole.ADMIN));

        assertThatThrownBy(() -> decoder.decode(forged)).isInstanceOf(JwtException.class);
    }

    @Test
    void rejectsWrongIssuerWrongAudienceAndNonUuidSubject() {
        AuthProperties props = propsWithSecret(randomSecret(32));
        SecretKey key = new SecretKeySpec(props.jwt().decodedSecret(), "HmacSHA256");
        JwtEncoder encoder = new NimbusJwtEncoder(new ImmutableSecret<>(key));
        JwtDecoder decoder = invokeDecoder(new JwtConfig(), key, props);
        Instant now = Instant.now();

        String badIssuer = encoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).build(),
                JwtClaimsSet.builder()
                        .issuer("evil-issuer")
                        .audience(List.of("documind-web"))
                        .subject(UUID.randomUUID().toString())
                        .issuedAt(now)
                        .expiresAt(now.plusSeconds(60))
                        .build())).getTokenValue();

        String badAudience = encoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).build(),
                JwtClaimsSet.builder()
                        .issuer("documind-api")
                        .audience(List.of("other-app"))
                        .subject(UUID.randomUUID().toString())
                        .issuedAt(now)
                        .expiresAt(now.plusSeconds(60))
                        .build())).getTokenValue();

        String badSubject = encoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).build(),
                JwtClaimsSet.builder()
                        .issuer("documind-api")
                        .audience(List.of("documind-web"))
                        .subject("not-a-uuid")
                        .issuedAt(now)
                        .expiresAt(now.plusSeconds(60))
                        .build())).getTokenValue();

        assertThatThrownBy(() -> decoder.decode(badIssuer)).isInstanceOf(JwtException.class);
        assertThatThrownBy(() -> decoder.decode(badAudience)).isInstanceOf(JwtException.class);
        assertThatThrownBy(() -> decoder.decode(badSubject)).isInstanceOf(JwtException.class);
    }

    private static JwtDecoder invokeDecoder(JwtConfig config, SecretKey key, AuthProperties props) {
        try {
            var method = JwtConfig.class.getDeclaredMethod("jwtDecoder", SecretKey.class, AuthProperties.class);
            method.setAccessible(true);
            return (JwtDecoder) method.invoke(config, key, props);
        } catch (ReflectiveOperationException ex) {
            throw new AssertionError(ex);
        }
    }
}
