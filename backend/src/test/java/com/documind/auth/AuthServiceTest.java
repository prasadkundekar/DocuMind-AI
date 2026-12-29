package com.documind.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.documind.common.InvalidInputException;
import com.documind.config.AuthProperties;
import com.documind.user.UserEntity;
import com.documind.user.UserRepository;
import com.documind.user.UserRole;
import com.documind.user.UserStatus;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

class AuthServiceTest {
    private static final Instant NOW = Instant.parse("2026-12-29T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private UserRepository users;
    private RefreshTokenRepository refreshTokenRepo;
    private JwtService jwtService;
    private PasswordEncoder passwordEncoder;
    private RefreshTokenService refreshTokenService;
    private AuthService authService;

    @BeforeEach
    void setUp() {
        users = mock(UserRepository.class);
        refreshTokenRepo = mock(RefreshTokenRepository.class);
        jwtService = mock(JwtService.class);
        // Cost 4 keeps unit tests fast while still using genuine BCrypt hashing.
        passwordEncoder = new BCryptPasswordEncoder(4);

        AuthProperties props = new AuthProperties(
                new AuthProperties.Jwt("unused", "documind-api", "documind-web", Duration.ofMinutes(15), Duration.ofSeconds(30)),
                new AuthProperties.Cookie("documind_refresh", "/api/v1/auth", true, "Lax", Duration.ofDays(7)),
                List.of("http://127.0.0.1:5173"));

        refreshTokenService = new RefreshTokenService(refreshTokenRepo, props, CLOCK);
        authService = new AuthService(
                users, passwordEncoder, jwtService, refreshTokenService, TransactionOperations.withoutTransaction(), CLOCK);

        when(jwtService.issueAccessToken(any())).thenReturn("jwt-access-token");
        when(jwtService.accessTokenTtlSeconds()).thenReturn(900L);
        when(refreshTokenRepo.save(any(RefreshTokenEntity.class))).thenAnswer(inv -> {
            RefreshTokenEntity entity = inv.getArgument(0);
            setField(entity, "id", UUID.randomUUID());
            return entity;
        });
    }

    @Test
    void rotateDeclaresNoRollbackForExpectedAuthExceptionsOnly() throws Exception {
        Method rotate = RefreshTokenService.class.getDeclaredMethod("rotate", String.class);
        Transactional tx = rotate.getAnnotation(Transactional.class);
        assertThat(tx).isNotNull();
        assertThat(tx.noRollbackFor())
                .containsExactlyInAnyOrder(InvalidTokenException.class, AccountDisabledException.class);
    }

    @Test
    void registerNormalizesEmailHashesPasswordAndAssignsUserRole() {
        when(users.existsByEmailIgnoreCase("alice@example.com")).thenReturn(false);
        when(users.saveAndFlush(any(UserEntity.class))).thenAnswer(inv -> {
            UserEntity user = inv.getArgument(0);
            setField(user, "id", UUID.randomUUID());
            return user;
        });

        AuthService.AuthResult result = authService.register(
                new RegisterRequest("  Alice@Example.COM ", "StrongPass123!", "  Alice Smith  "));

        assertThat(result.response().user().email()).isEqualTo("alice@example.com");
        assertThat(result.response().user().displayName()).isEqualTo("Alice Smith");
        assertThat(result.response().user().role()).isEqualTo(UserRole.USER);
        assertThat(result.response().user().status()).isEqualTo(UserStatus.ACTIVE);
        assertThat(result.response().accessToken()).isEqualTo("jwt-access-token");
        assertThat(result.refreshToken()).isNotBlank();

        ArgumentCaptor<UserEntity> userCaptor = ArgumentCaptor.forClass(UserEntity.class);
        verify(users).saveAndFlush(userCaptor.capture());
        assertThat(userCaptor.getValue().getPasswordHash()).isNotEqualTo("StrongPass123!");
        assertThat(passwordEncoder.matches("StrongPass123!", userCaptor.getValue().getPasswordHash())).isTrue();

        ArgumentCaptor<RefreshTokenEntity> tokenCaptor = ArgumentCaptor.forClass(RefreshTokenEntity.class);
        verify(refreshTokenRepo).save(tokenCaptor.capture());
        assertThat(tokenCaptor.getValue().getTokenHash())
                .isEqualTo(RefreshTokenService.hashToken(result.refreshToken()))
                .isNotEqualTo(result.refreshToken());
    }

    @Test
    void registerRejectsDuplicateEmail() {
        when(users.existsByEmailIgnoreCase("alice@example.com")).thenReturn(true);

        assertThatThrownBy(() -> authService.register(
                new RegisterRequest("alice@example.com", "StrongPass123!", "Alice")))
                .isInstanceOf(EmailAlreadyExistsException.class);
        verify(users, never()).saveAndFlush(any());
    }

    @Test
    void registerMapsOnlyEmailUniqueConstraintToConflict() {
        when(users.existsByEmailIgnoreCase("alice@example.com")).thenReturn(false);
        when(users.saveAndFlush(any(UserEntity.class)))
                .thenThrow(new DataIntegrityViolationException("duplicate key violates unique constraint \"uq_users_email_lower\""))
                .thenThrow(new DataIntegrityViolationException("violates check constraint \"chk_users_display_name_len\""));

        assertThatThrownBy(() -> authService.register(
                new RegisterRequest("alice@example.com", "StrongPass123!", "Alice")))
                .isInstanceOf(EmailAlreadyExistsException.class);

        assertThatThrownBy(() -> authService.register(
                new RegisterRequest("alice@example.com", "StrongPass123!", "Alice")))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void registerRejectsPasswordOver72Utf8BytesWithInvalidInputException() {
        String multiBytePassword = "\u00e9".repeat(40); // 40 chars, 80 UTF-8 bytes
        assertThatThrownBy(() -> authService.register(
                new RegisterRequest("alice@example.com", multiBytePassword, "Alice")))
                .isInstanceOf(InvalidInputException.class)
                .hasMessageContaining("72 bytes");
    }

    @Test
    void loginSucceedsWithValidCredentials() throws Exception {
        UserEntity alice = createUser("alice@example.com", "StrongPass123!", UserStatus.ACTIVE);
        when(users.findByEmailIgnoreCase("alice@example.com")).thenReturn(Optional.of(alice));

        AuthService.AuthResult result = authService.login(new LoginRequest("ALICE@example.com", "StrongPass123!"));

        assertThat(result.response().tokenType()).isEqualTo("Bearer");
        assertThat(result.response().user().email()).isEqualTo("alice@example.com");
        assertThat(result.refreshToken()).isNotBlank();
    }

    @Test
    void loginRejectsInvalidPasswordAndUnknownEmailWithGenericError() throws Exception {
        UserEntity alice = createUser("alice@example.com", "StrongPass123!", UserStatus.ACTIVE);
        when(users.findByEmailIgnoreCase("alice@example.com")).thenReturn(Optional.of(alice));
        when(users.findByEmailIgnoreCase("nobody@example.com")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> authService.login(new LoginRequest("alice@example.com", "WrongPass!")))
                .isInstanceOf(InvalidCredentialsException.class)
                .hasMessage("Invalid email or password.");

        assertThatThrownBy(() -> authService.login(new LoginRequest("nobody@example.com", "AnyPass!")))
                .isInstanceOf(InvalidCredentialsException.class)
                .hasMessage("Invalid email or password.");
    }

    @Test
    void loginRejectsDisabledOrLockedAccountAfterVerifyingPassword() throws Exception {
        UserEntity disabled = createUser("alice@example.com", "StrongPass123!", UserStatus.DISABLED);
        when(users.findByEmailIgnoreCase("alice@example.com")).thenReturn(Optional.of(disabled));

        assertThatThrownBy(() -> authService.login(new LoginRequest("alice@example.com", "StrongPass123!")))
                .isInstanceOf(AccountDisabledException.class);
    }

    @Test
    void refreshRotatesTokenWithinSameFamily() throws Exception {
        UserEntity alice = createUser("alice@example.com", "StrongPass123!", UserStatus.ACTIVE);
        UUID familyId = UUID.randomUUID();
        String oldRaw = "old-raw-token";
        RefreshTokenEntity existing = new RefreshTokenEntity(
                alice, RefreshTokenService.hashToken(oldRaw), familyId, NOW.plus(Duration.ofDays(3)), NOW.minus(Duration.ofDays(1)));
        setField(existing, "id", UUID.randomUUID());

        when(refreshTokenRepo.findByTokenHashForUpdate(RefreshTokenService.hashToken(oldRaw)))
                .thenReturn(Optional.of(existing));
        when(refreshTokenRepo.markRotated(eq(existing.getId()), eq(NOW), any(UUID.class))).thenReturn(1);

        AuthService.AuthResult rotated = authService.refresh(oldRaw);

        assertThat(rotated.refreshToken()).isNotEqualTo(oldRaw);
        ArgumentCaptor<RefreshTokenEntity> savedCaptor = ArgumentCaptor.forClass(RefreshTokenEntity.class);
        verify(refreshTokenRepo).save(savedCaptor.capture());
        assertThat(savedCaptor.getValue().getFamilyId()).isEqualTo(familyId);
        verify(refreshTokenRepo).markRotated(existing.getId(), NOW, savedCaptor.getValue().getId());
        verify(refreshTokenRepo, never()).revokeFamily(any(), any());
    }

    @Test
    void refreshReuseRevokesEntireFamilyInSameTransaction() throws Exception {
        UserEntity alice = createUser("alice@example.com", "StrongPass123!", UserStatus.ACTIVE);
        UUID familyId = UUID.randomUUID();
        String reusedRaw = "reused-token";
        RefreshTokenEntity revoked = new RefreshTokenEntity(
                alice, RefreshTokenService.hashToken(reusedRaw), familyId, NOW.plus(Duration.ofDays(3)), NOW.minus(Duration.ofDays(1)));
        setField(revoked, "id", UUID.randomUUID());
        setField(revoked, "revokedAt", NOW.minus(Duration.ofMinutes(5)));

        when(refreshTokenRepo.findByTokenHashForUpdate(RefreshTokenService.hashToken(reusedRaw)))
                .thenReturn(Optional.of(revoked));

        assertThatThrownBy(() -> authService.refresh(reusedRaw)).isInstanceOf(InvalidTokenException.class);
        verify(refreshTokenRepo).revokeFamily(familyId, NOW);
    }

    @Test
    void concurrentRefreshRaceRevokesFamilyAndRejectsLoser() throws Exception {
        UserEntity alice = createUser("alice@example.com", "StrongPass123!", UserStatus.ACTIVE);
        UUID familyId = UUID.randomUUID();
        String raw = "contended-token";
        RefreshTokenEntity existing = new RefreshTokenEntity(
                alice, RefreshTokenService.hashToken(raw), familyId, NOW.plus(Duration.ofDays(3)), NOW.minus(Duration.ofDays(1)));
        setField(existing, "id", UUID.randomUUID());

        when(refreshTokenRepo.findByTokenHashForUpdate(RefreshTokenService.hashToken(raw)))
                .thenReturn(Optional.of(existing));
        when(refreshTokenRepo.markRotated(eq(existing.getId()), eq(NOW), any(UUID.class))).thenReturn(0);

        assertThatThrownBy(() -> authService.refresh(raw)).isInstanceOf(InvalidTokenException.class);
        verify(refreshTokenRepo).revokeFamily(familyId, NOW);
    }

    @Test
    void refreshRevokesFamilyWhenExpiredOrUserDisabled() throws Exception {
        UserEntity active = createUser("alice@example.com", "StrongPass123!", UserStatus.ACTIVE);
        UUID expiredFamily = UUID.randomUUID();
        RefreshTokenEntity expired = new RefreshTokenEntity(
                active, RefreshTokenService.hashToken("expired-tok"), expiredFamily, NOW.minusSeconds(1), NOW.minus(Duration.ofDays(8)));
        when(refreshTokenRepo.findByTokenHashForUpdate(RefreshTokenService.hashToken("expired-tok")))
                .thenReturn(Optional.of(expired));

        assertThatThrownBy(() -> authService.refresh("expired-tok")).isInstanceOf(InvalidTokenException.class);
        verify(refreshTokenRepo).revokeFamily(expiredFamily, NOW);

        UserEntity locked = createUser("bob@example.com", "StrongPass123!", UserStatus.LOCKED);
        UUID lockedFamily = UUID.randomUUID();
        RefreshTokenEntity lockedToken = new RefreshTokenEntity(
                locked, RefreshTokenService.hashToken("locked-tok"), lockedFamily, NOW.plus(Duration.ofDays(2)), NOW.minus(Duration.ofDays(1)));
        when(refreshTokenRepo.findByTokenHashForUpdate(RefreshTokenService.hashToken("locked-tok")))
                .thenReturn(Optional.of(lockedToken));

        assertThatThrownBy(() -> authService.refresh("locked-tok")).isInstanceOf(AccountDisabledException.class);
        verify(refreshTokenRepo).revokeFamily(lockedFamily, NOW);
    }

    @Test
    void logoutRevokesTokenFamily() throws Exception {
        UserEntity alice = createUser("alice@example.com", "StrongPass123!", UserStatus.ACTIVE);
        UUID familyId = UUID.randomUUID();
        RefreshTokenEntity existing = new RefreshTokenEntity(
                alice, RefreshTokenService.hashToken("logout-tok"), familyId, NOW.plus(Duration.ofDays(5)), NOW);
        when(refreshTokenRepo.findByTokenHashForUpdate(RefreshTokenService.hashToken("logout-tok")))
                .thenReturn(Optional.of(existing));

        authService.logout("logout-tok");
        verify(refreshTokenRepo).revokeFamily(familyId, NOW);
    }

    private UserEntity createUser(String email, String rawPassword, UserStatus status) throws Exception {
        UserEntity user = new UserEntity(email, passwordEncoder.encode(rawPassword), "User", UserRole.USER, status, NOW);
        setField(user, "id", UUID.randomUUID());
        return user;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
