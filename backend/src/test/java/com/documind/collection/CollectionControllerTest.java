package com.documind.collection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.documind.auth.JwtService;
import com.documind.common.PageResponse;
import com.documind.config.AuthProperties;
import com.documind.config.JwtConfig;
import com.documind.config.SecurityConfig;
import com.documind.config.TimeConfig;
import com.documind.user.UserEntity;
import com.documind.user.UserRepository;
import com.documind.user.UserRole;
import com.documind.user.UserStatus;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(CollectionController.class)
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
class CollectionControllerTest {
    @Autowired MockMvc mvc;
    @Autowired JwtService jwtService;
    @MockitoBean CollectionService collectionService;
    @MockitoBean UserRepository userRepository;

    private UUID ownerId;
    private String ownerJwt;

    @BeforeEach
    void setUp() throws Exception {
        ownerId = UUID.randomUUID();
        UserEntity owner = user(ownerId, UserRole.USER, UserStatus.ACTIVE);
        ownerJwt = jwtService.issueAccessToken(owner);
        when(userRepository.findById(ownerId)).thenReturn(Optional.of(owner));
    }

    @Test
    void rejectsUnauthenticatedRequestsWith401ProblemJson() throws Exception {
        UUID id = UUID.randomUUID();
        mvc.perform(get("/api/v1/collections"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().exists("X-Request-ID"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        mvc.perform(post("/api/v1/collections").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"A\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        mvc.perform(get("/api/v1/collections/" + id))
                .andExpect(status().isUnauthorized());
        mvc.perform(patch("/api/v1/collections/" + id).contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"B\"}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(delete("/api/v1/collections/" + id))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void rejectsDisabledUserWithAccountUnavailable403() throws Exception {
        UUID disabledId = UUID.randomUUID();
        UserEntity disabled = user(disabledId, UserRole.USER, UserStatus.DISABLED);
        String disabledJwt = jwtService.issueAccessToken(disabled);
        when(userRepository.findById(disabledId)).thenReturn(Optional.of(disabled));

        mvc.perform(get("/api/v1/collections").header("Authorization", "Bearer " + disabledJwt))
                .andExpect(status().isForbidden())
                .andExpect(header().exists("X-Request-ID"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("ACCOUNT_UNAVAILABLE"));
    }

    @Test
    void createsCollectionUsingJwtOwnerIgnoringClientOwnerId() throws Exception {
        UUID colId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-29T10:00:00Z");
        when(collectionService.create(eq(ownerId), any(CreateCollectionRequest.class)))
                .thenReturn(new CollectionResponse(colId, "Research", "Papers", 0, now, now));

        mvc.perform(post("/api/v1/collections")
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"Research","description":"Papers","ownerId":"00000000-0000-0000-0000-000000000099"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(header().exists("X-Request-ID"))
                .andExpect(jsonPath("$.id").value(colId.toString()))
                .andExpect(jsonPath("$.name").value("Research"))
                .andExpect(jsonPath("$.documentCount").value(0));

        ArgumentCaptor<UUID> ownerCaptor = ArgumentCaptor.forClass(UUID.class);
        verify(collectionService).create(ownerCaptor.capture(), any(CreateCollectionRequest.class));
        assertThat(ownerCaptor.getValue()).isEqualTo(ownerId);
    }

    @Test
    void validatesBlankNameAndHandlesDuplicate409ProblemJson() throws Exception {
        mvc.perform(post("/api/v1/collections")
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.errors.name").exists());

        when(collectionService.create(eq(ownerId), any(CreateCollectionRequest.class)))
                .thenThrow(new CollectionAlreadyExistsException("A collection with this name already exists."));

        mvc.perform(post("/api/v1/collections")
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Research\"}"))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.title").value("Collection already exists"));
    }

    @Test
    void listsGetsUpdatesAndDeletesCollectionsWithConsistent404ForOtherUsers() throws Exception {
        UUID colId = UUID.randomUUID();
        UUID otherColId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-29T10:00:00Z");
        CollectionResponse item = new CollectionResponse(colId, "Specs", "API docs", 7, now, now);

        when(collectionService.list(ownerId, 0, 10, "name,asc"))
                .thenReturn(new PageResponse<>(List.of(item), 0, 10, 1, 1));
        when(collectionService.get(ownerId, colId)).thenReturn(item);
        when(collectionService.get(ownerId, otherColId))
                .thenThrow(new CollectionNotFoundException("Collection not found."));
        when(collectionService.update(eq(ownerId), eq(colId), any(UpdateCollectionRequest.class)))
                .thenReturn(new CollectionResponse(colId, "Updated", "Desc", 7, now, now));
        doThrow(new CollectionNotFoundException("Collection not found."))
                .when(collectionService).delete(ownerId, otherColId);

        mvc.perform(get("/api/v1/collections?page=0&size=10&sort=name,asc")
                        .header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].name").value("Specs"))
                .andExpect(jsonPath("$.content[0].documentCount").value(7))
                .andExpect(jsonPath("$.totalElements").value(1));

        mvc.perform(get("/api/v1/collections/" + colId).header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.documentCount").value(7));

        mvc.perform(get("/api/v1/collections/" + otherColId).header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));

        mvc.perform(patch("/api/v1/collections/" + colId)
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Updated\",\"description\":\"Desc\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Updated"));

        mvc.perform(delete("/api/v1/collections/" + colId).header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isNoContent());

        mvc.perform(delete("/api/v1/collections/" + otherColId).header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }

    private static UserEntity user(UUID id, UserRole role, UserStatus status) throws Exception {
        UserEntity entity = new UserEntity("alice@example.com", "hash", "Alice", role, status, Instant.now());
        Field f = UserEntity.class.getDeclaredField("id");
        f.setAccessible(true);
        f.set(entity, id);
        return entity;
    }
}

