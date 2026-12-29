package com.documind.system;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.documind.auth.JwtService;
import com.documind.config.AuthProperties;
import com.documind.config.JwtConfig;
import com.documind.config.SecurityConfig;
import com.documind.config.TimeConfig;
import com.documind.system.SystemStatus.Components;
import com.documind.system.SystemStatus.State;
import com.documind.user.UserEntity;
import com.documind.user.UserRepository;
import com.documind.user.UserRole;
import com.documind.user.UserStatus;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(SystemStatusController.class)
@Import({SecurityConfig.class, JwtConfig.class, JwtService.class, TimeConfig.class})
@EnableConfigurationProperties(AuthProperties.class)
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
class SystemStatusControllerTest {
    @Autowired MockMvc mvc;
    @Autowired JwtService jwtService;
    @MockitoBean SystemStatusService service;
    @MockitoBean UserRepository userRepository;

    @Test
    void returnsComponentStates() throws Exception {
        when(service.current()).thenReturn(
                new SystemStatus(State.DEGRADED, new Components(State.UP, State.UP, State.DOWN)));

        mvc.perform(get("/api/v1/system/status"))
                .andExpect(status().isOk())
                .andExpect(header().exists("X-Request-ID"))
                .andExpect(jsonPath("$.status").value("DEGRADED"))
                .andExpect(jsonPath("$.components.aiService").value("DOWN"));
    }

    @Test
    void hidesInternalErrorDetails() throws Exception {
        when(service.current()).thenThrow(new IllegalStateException("secret detail"));

        mvc.perform(get("/api/v1/system/status"))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("An unexpected error occurred."));
    }

    @Test
    void doesNotLeakIllegalArgumentExceptionMessage() throws Exception {
        when(service.current()).thenThrow(new IllegalArgumentException("internal sql detail"));

        mvc.perform(get("/api/v1/system/status"))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("An unexpected error occurred."));
    }

    @Test
    void publicStatusRemainsAccessibleWithStaleDisabledBearerToken() throws Exception {
        UUID id = UUID.randomUUID();
        UserEntity disabled = new UserEntity("alice@example.com", "hash", "Alice", UserRole.USER, UserStatus.DISABLED, Instant.now());
        Field f = UserEntity.class.getDeclaredField("id");
        f.setAccessible(true);
        f.set(disabled, id);
        String jwt = jwtService.issueAccessToken(disabled);
        when(userRepository.findById(id)).thenReturn(Optional.of(disabled));
        when(service.current()).thenReturn(
                new SystemStatus(State.UP, new Components(State.UP, State.UP, State.UP)));

        mvc.perform(get("/api/v1/system/status").header("Authorization", "Bearer " + jwt))
                .andExpect(status().isOk());
    }
}
