package com.documind.user;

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

@WebMvcTest(UserController.class)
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
class UserControllerTest {
    @Autowired MockMvc mvc;
    @Autowired JwtService jwtService;
    @MockitoBean UserService userService;
    @MockitoBean UserRepository userRepository;

    private static UserEntity user(UUID id, UserRole role, UserStatus status) throws Exception {
        UserEntity entity = new UserEntity("alice@example.com", "hash", "Alice", role, status, Instant.parse("2026-12-29T10:00:00Z"));
        Field f = UserEntity.class.getDeclaredField("id");
        f.setAccessible(true);
        f.set(entity, id);
        return entity;
    }

    @Test
    void rejectsUnauthenticatedRequestWithProblemJson() throws Exception {
        mvc.perform(get("/api/v1/users/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().exists("X-Request-ID"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @Test
    void rejectsInvalidJwtWithProblemJson() throws Exception {
        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer not-a-real-jwt"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().exists("X-Request-ID"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @Test
    void rejectsDisabledAndLockedUserEvenWithValidJwt() throws Exception {
        UUID disabledId = UUID.randomUUID();
        UserEntity disabled = user(disabledId, UserRole.USER, UserStatus.DISABLED);
        String disabledJwt = jwtService.issueAccessToken(disabled);
        when(userRepository.findById(disabledId)).thenReturn(Optional.of(disabled));

        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + disabledJwt))
                .andExpect(status().isForbidden())
                .andExpect(header().exists("X-Request-ID"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("ACCOUNT_UNAVAILABLE"))
                .andExpect(jsonPath("$.detail").value("Account is disabled or locked."));

        UUID lockedId = UUID.randomUUID();
        UserEntity locked = user(lockedId, UserRole.USER, UserStatus.LOCKED);
        String lockedJwt = jwtService.issueAccessToken(locked);
        when(userRepository.findById(lockedId)).thenReturn(Optional.of(locked));

        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + lockedJwt))
                .andExpect(status().isForbidden())
                .andExpect(header().exists("X-Request-ID"))
                .andExpect(jsonPath("$.code").value("ACCOUNT_UNAVAILABLE"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @Test
    void returnsProfileForActiveAuthenticatedUser() throws Exception {
        UUID id = UUID.randomUUID();
        UserEntity active = user(id, UserRole.USER, UserStatus.ACTIVE);
        String jwt = jwtService.issueAccessToken(active);
        when(userRepository.findById(id)).thenReturn(Optional.of(active));
        when(userService.getProfile(id)).thenReturn(UserResponse.from(active));

        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + jwt))
                .andExpect(status().isOk())
                .andExpect(header().exists("X-Request-ID"))
                .andExpect(jsonPath("$.id").value(id.toString()))
                .andExpect(jsonPath("$.email").value("alice@example.com"))
                .andExpect(jsonPath("$.role").value("USER"));
    }

    @Test
    void rejectsDeletedUserEvenWithValidJwt() throws Exception {
        UUID id = UUID.randomUUID();
        UserEntity ghost = user(id, UserRole.USER, UserStatus.ACTIVE);
        String jwt = jwtService.issueAccessToken(ghost);
        when(userRepository.findById(id)).thenReturn(Optional.empty());

        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + jwt))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }
}

