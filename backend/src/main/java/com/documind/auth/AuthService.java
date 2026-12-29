package com.documind.auth;

import com.documind.common.InvalidInputException;
import com.documind.user.UserEntity;
import com.documind.user.UserRepository;
import com.documind.user.UserResponse;
import com.documind.user.UserRole;
import com.documind.user.UserStatus;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Locale;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

@Service
public class AuthService {
    private static final int BCRYPT_MAX_BYTES = 72;
    private static final String EMAIL_UNIQUE_CONSTRAINT = "uq_users_email_lower";

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final RefreshTokenService refreshTokens;
    private final TransactionOperations transactions;
    private final Clock clock;
    private final String dummyHash;

    public AuthService(
            UserRepository users,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            RefreshTokenService refreshTokens,
            TransactionOperations transactions,
            Clock clock) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.refreshTokens = refreshTokens;
        this.transactions = transactions;
        this.clock = clock;
        // Equalizes timing when login is attempted with a non-existent email.
        this.dummyHash = passwordEncoder.encode("timing-mitigation-placeholder");
    }

    public record AuthResult(AuthResponse response, String refreshToken) {}

    public AuthResult register(RegisterRequest request) {
        String email = normalizeEmail(request.email());
        String displayName = request.displayName().trim();
        validatePasswordByteLength(request.password());

        if (displayName.isEmpty()) {
            throw new InvalidInputException("Display name is required.");
        }

        // Hash outside the DB transaction so Hikari connections are never held during BCrypt CPU work.
        String hash = passwordEncoder.encode(request.password());

        return transactions.execute(status -> {
            if (users.existsByEmailIgnoreCase(email)) {
                throw new EmailAlreadyExistsException("An account with this email already exists.");
            }
            // Always assign USER role and ACTIVE status regardless of client input.
            UserEntity user = new UserEntity(email, hash, displayName, UserRole.USER, UserStatus.ACTIVE, clock.instant());
            UserEntity saved;
            try {
                saved = users.saveAndFlush(user);
            } catch (DataIntegrityViolationException ex) {
                if (isEmailUniqueViolation(ex)) {
                    throw new EmailAlreadyExistsException("An account with this email already exists.");
                }
                throw ex;
            }
            return issueTokens(saved);
        });
    }

    public AuthResult login(LoginRequest request) {
        String email = normalizeEmail(request.email());
        UserEntity user = users.findByEmailIgnoreCase(email).orElse(null);

        // Verify password outside the DB transaction to avoid holding a connection during BCrypt.
        if (user == null) {
            passwordEncoder.matches(request.password(), dummyHash);
            throw new InvalidCredentialsException("Invalid email or password.");
        }

        if (!passwordEncoder.matches(request.password(), user.getPasswordHash())) {
            throw new InvalidCredentialsException("Invalid email or password.");
        }

        if (!user.isActive()) {
            throw new AccountDisabledException("Account is disabled or locked.");
        }

        return transactions.execute(status -> issueTokens(user));
    }

    public AuthResult refresh(String rawRefreshToken) {
        RefreshTokenService.RotationResult rotation = refreshTokens.rotate(rawRefreshToken);
        String accessToken = jwtService.issueAccessToken(rotation.user());
        return new AuthResult(
                AuthResponse.bearer(accessToken, jwtService.accessTokenTtlSeconds(), UserResponse.from(rotation.user())),
                rotation.newRawToken());
    }

    public void logout(String rawRefreshToken) {
        refreshTokens.revokeByRawToken(rawRefreshToken);
    }

    private AuthResult issueTokens(UserEntity user) {
        String accessToken = jwtService.issueAccessToken(user);
        RefreshTokenService.IssuedRefreshToken refresh = refreshTokens.issueNewFamily(user);
        return new AuthResult(
                AuthResponse.bearer(accessToken, jwtService.accessTokenTtlSeconds(), UserResponse.from(user)),
                refresh.rawToken());
    }

    private static boolean isEmailUniqueViolation(Throwable error) {
        Throwable current = error;
        while (current != null) {
            String message = current.getMessage();
            if (message != null && message.toLowerCase(Locale.ROOT).contains(EMAIL_UNIQUE_CONSTRAINT)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static String normalizeEmail(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    private static void validatePasswordByteLength(String password) {
        if (password.getBytes(StandardCharsets.UTF_8).length > BCRYPT_MAX_BYTES) {
            throw new InvalidInputException("Password must be at most 72 bytes in UTF-8 encoding.");
        }
    }
}
