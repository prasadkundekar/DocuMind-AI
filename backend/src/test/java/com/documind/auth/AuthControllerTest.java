package com.documind.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.documind.config.JwtConfig;
import com.documind.config.SecurityConfig;
import com.documind.config.TimeConfig;
import com.documind.user.UserEntity;
import com.documind.user.UserRepository;
import com.documind.user.UserResponse;
import com.documind.user.UserRole;
import com.documind.user.UserStatus;
import jakarta.servlet.http.Cookie;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(AuthController.class)
@Import({SecurityConfig.class, JwtConfig.class, JwtService.class, TimeConfig.class, CookieHelper.class})
@EnableConfigurationProperties(com.documind.config.AuthProperties.class)
@TestPropertySource(properties = {
    "documind.auth.jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
    "documind.auth.jwt.issuer=documind-api",
    "documind.auth.jwt.audience=documind-web",
    "documind.auth.jwt.access-token-ttl=15m",
    "documind.auth.jwt.clock-skew=30s",
    "documind.auth.cookie.name=documind_refresh",
    "documind.auth.cookie.path=/api/v1/auth",
    "documind.auth.cookie.secure=true",
    "documind.auth.cookie.same-site=Lax",
    "documind.auth.cookie.refresh-token-ttl=7d",
    "documind.auth.allowed-origins=http://127.0.0.1:5173"
})
class AuthControllerTest {
    @Autowired MockMvc mvc;
    @Autowired JwtService jwtService;
    @MockitoBean AuthService authService;
    @MockitoBean UserRepository userRepository;

    private static AuthService.AuthResult sampleResult(UserRole role) {
        UserResponse user = new UserResponse(
                UUID.randomUUID(), "alice@example.com", "Alice", role, UserStatus.ACTIVE, Instant.parse("2026-12-29T10:00:00Z"));
        return new AuthService.AuthResult(AuthResponse.bearer("access-jwt", 900, user), "raw-refresh-token");
    }

    @Test
    void registerReturns201SetsSecureHttpOnlyCookieAndIgnoresAdminRole() throws Exception {
        when(authService.register(any(RegisterRequest.class))).thenReturn(sampleResult(UserRole.USER));

        mvc.perform(post("/api/v1/auth/register")
                        .header("Origin", "http://127.0.0.1:5173")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"alice@example.com","password":"StrongPassword123!","displayName":"Alice","role":"ADMIN"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(header().exists("X-Request-ID"))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, Matchers.allOf(
                        Matchers.containsString("documind_refresh=raw-refresh-token"),
                        Matchers.containsString("HttpOnly"),
                        Matchers.containsString("Secure"),
                        Matchers.containsString("SameSite=Lax"),
                        Matchers.containsString("Path=/api/v1/auth"))))
                .andExpect(jsonPath("$.accessToken").value("access-jwt"))
                .andExpect(jsonPath("$.user.role").value("USER"));

        ArgumentCaptor<RegisterRequest> captor = ArgumentCaptor.forClass(RegisterRequest.class);
        verify(authService).register(captor.capture());
        assertThat(captor.getValue().email()).isEqualTo("alice@example.com");
    }

    @Test
    void registerValidationErrorUsesProblemJson() throws Exception {
        mvc.perform(post("/api/v1/auth/register")
                        .header("Origin", "http://127.0.0.1:5173")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"bad-email","password":"short","displayName":""}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.title").value("Validation failed"))
                .andExpect(jsonPath("$.errors.email").exists())
                .andExpect(jsonPath("$.errors.password").exists())
                .andExpect(jsonPath("$.errors.displayName").exists());
    }

    @Test
    void registerDuplicateEmailReturns409ProblemJson() throws Exception {
        when(authService.register(any(RegisterRequest.class)))
                .thenThrow(new EmailAlreadyExistsException("An account with this email already exists."));

        mvc.perform(post("/api/v1/auth/register")
                        .header("Origin", "http://127.0.0.1:5173")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"alice@example.com","password":"StrongPassword123!","displayName":"Alice"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(409));
    }

    @Test
    void rejectsCrossOriginLoginAndRegisterAndNullOrigin() throws Exception {
        mvc.perform(post("/api/v1/auth/login")
                        .header("Origin", "https://evil.example.com")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"alice@example.com","password":"StrongPassword123!"}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));

        mvc.perform(post("/api/v1/auth/register")
                        .header("Origin", "null")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"alice@example.com","password":"StrongPassword123!","displayName":"Alice"}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));

        mvc.perform(post("/api/v1/auth/login")
                        .header("Referer", "https://evil.example.com/phish")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"alice@example.com","password":"StrongPassword123!"}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @Test
    void loginReturns200AndInvalidCredentialsReturns401ProblemJson() throws Exception {
        when(authService.login(any(LoginRequest.class)))
                .thenReturn(sampleResult(UserRole.USER))
                .thenThrow(new InvalidCredentialsException("Invalid email or password."));

        mvc.perform(post("/api/v1/auth/login")
                        .header("Origin", "http://127.0.0.1:5173")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"alice@example.com","password":"StrongPassword123!"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").value("access-jwt"));

        mvc.perform(post("/api/v1/auth/login")
                        .header("Origin", "http://127.0.0.1:5173")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"alice@example.com","password":"WrongPassword!"}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Invalid email or password."));
    }

    @Test
    void refreshRequiresCsrfAndRotatesCookie() throws Exception {
        when(authService.refresh("old-cookie")).thenReturn(sampleResult(UserRole.USER));

        // Missing CSRF token -> 403 problem+json
        mvc.perform(post("/api/v1/auth/refresh")
                        .header("Origin", "http://127.0.0.1:5173")
                        .cookie(new Cookie("documind_refresh", "old-cookie")))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));

        // Matching double-submit CSRF cookie + header -> 200
        mvc.perform(post("/api/v1/auth/refresh")
                        .header("Origin", "http://127.0.0.1:5173")
                        .header("X-XSRF-TOKEN", "csrf-123")
                        .cookie(new Cookie("XSRF-TOKEN", "csrf-123"), new Cookie("documind_refresh", "old-cookie")))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.SET_COOKIE, Matchers.containsString("documind_refresh=raw-refresh-token")))
                .andExpect(jsonPath("$.accessToken").value("access-jwt"));
    }

    @Test
    void refreshFailureClearsCookieAndReturns401ProblemJson() throws Exception {
        when(authService.refresh("reused")).thenThrow(new InvalidTokenException("Refresh token has been revoked."));

        mvc.perform(post("/api/v1/auth/refresh")
                        .header("Origin", "http://127.0.0.1:5173")
                        .header("X-XSRF-TOKEN", "csrf-123")
                        .cookie(new Cookie("XSRF-TOKEN", "csrf-123"), new Cookie("documind_refresh", "reused")))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, Matchers.containsString("Max-Age=0")));
    }

    @Test
    void logoutRequiresCsrfRevokesAndClearsCookie() throws Exception {
        mvc.perform(post("/api/v1/auth/logout")
                        .header("Origin", "http://127.0.0.1:5173")
                        .cookie(new Cookie("documind_refresh", "tok")))
                .andExpect(status().isForbidden())
                .andExpect(header().exists("X-Request-ID"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));

        mvc.perform(post("/api/v1/auth/logout")
                        .header("Origin", "http://127.0.0.1:5173")
                        .header("X-XSRF-TOKEN", "csrf-abc")
                        .cookie(new Cookie("XSRF-TOKEN", "csrf-abc"), new Cookie("documind_refresh", "tok")))
                .andExpect(status().isNoContent())
                .andExpect(header().string(HttpHeaders.SET_COOKIE, Matchers.containsString("Max-Age=0")));

        verify(authService).logout("tok");
    }

    @Test
    void csrfEndpointReturns204AndSetsNonHttpOnlyXsrfCookie() throws Exception {
        var result = mvc.perform(get("/api/v1/auth/csrf"))
                .andExpect(status().isNoContent())
                .andExpect(header().exists("X-Request-ID"))
                .andReturn();

        Cookie xsrf = result.getResponse().getCookie("XSRF-TOKEN");
        assertThat(xsrf).isNotNull();
        assertThat(xsrf.getValue()).isNotBlank();
        assertThat(xsrf.isHttpOnly()).isFalse();
        assertThat(xsrf.getSecure()).isTrue();
        assertThat(xsrf.getPath()).isEqualTo("/");
        assertThat(xsrf.getAttribute("SameSite")).isEqualTo("Lax");
    }

    @Test
    void rejectsNonCanonicalAuthPaths() throws Exception {
        for (String path : new String[] {
            "/api/v1/auth/refresh/",
            "/api/v1/auth/%72efresh",
            "/api/v1/auth/refresh;foo=bar"
        }) {
            mvc.perform(post(path).header("Origin", "http://127.0.0.1:5173"))
                    .andExpect(status().isBadRequest())
                    .andExpect(header().exists("X-Request-ID"))
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        }
    }

    @Test
    void staleDisabledBearerTokenDoesNotBlockLogoutOrCsrf() throws Exception {
        UUID id = UUID.randomUUID();
        UserEntity disabled = new UserEntity("alice@example.com", "hash", "Alice", UserRole.USER, UserStatus.DISABLED, Instant.now());
        Field f = UserEntity.class.getDeclaredField("id");
        f.setAccessible(true);
        f.set(disabled, id);
        String jwt = jwtService.issueAccessToken(disabled);
        when(userRepository.findById(id)).thenReturn(Optional.of(disabled));

        mvc.perform(get("/api/v1/auth/csrf").header("Authorization", "Bearer " + jwt))
                .andExpect(status().isNoContent());

        mvc.perform(post("/api/v1/auth/logout")
                        .header("Authorization", "Bearer " + jwt)
                        .header("Origin", "http://127.0.0.1:5173")
                        .header("X-XSRF-TOKEN", "csrf-abc")
                        .cookie(new Cookie("XSRF-TOKEN", "csrf-abc"), new Cookie("documind_refresh", "tok")))
                .andExpect(status().isNoContent());
    }
}

