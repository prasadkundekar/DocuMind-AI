package com.documind.document;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.documind.auth.JwtService;
import com.documind.config.AuthProperties;
import com.documind.config.JwtConfig;
import com.documind.config.SecurityConfig;
import com.documind.config.TimeConfig;
import com.documind.processing.ProcessingConflictException;
import com.documind.processing.ProcessingJobService;
import com.documind.processing.ProcessingJobState;
import com.documind.processing.ProcessingStatusResponse;
import com.documind.user.UserEntity;
import com.documind.user.UserRepository;
import com.documind.user.UserRole;
import com.documind.user.UserStatus;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(DocumentController.class)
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
class DocumentProcessingControllerTest {
    @Autowired MockMvc mvc;
    @Autowired JwtService jwtService;
    @MockitoBean DocumentService documentService;
    @MockitoBean ProcessingJobService processingJobService;
    @MockitoBean UserRepository userRepository;

    private UUID ownerId;
    private String ownerJwt;

    @BeforeEach
    void setUp() throws Exception {
        ownerId = UUID.randomUUID();
        UserEntity owner = new UserEntity("alice@example.com", "hash", "Alice", UserRole.USER, UserStatus.ACTIVE, Instant.now());
        Field f = UserEntity.class.getDeclaredField("id");
        f.setAccessible(true);
        f.set(owner, ownerId);
        ownerJwt = jwtService.issueAccessToken(owner);
        when(userRepository.findById(ownerId)).thenReturn(Optional.of(owner));
    }

    @Test
    void reprocessAndProcessingStatusEnforceAuthAndOmitInternalFields() throws Exception {
        UUID docId = UUID.randomUUID();
        UUID conflictId = UUID.randomUUID();
        UUID foreignId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-30T01:00:00Z");

        mvc.perform(post("/api/v1/documents/" + docId + "/reprocess")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/documents/" + docId + "/processing")).andExpect(status().isUnauthorized());

        when(processingJobService.requestReprocess(ownerId, docId))
                .thenReturn(new DocumentResponse(docId, null, null, "spec.pdf", DocumentContentValidator.MEDIA_PDF, 100, "a".repeat(64), DocumentStatus.READY, null, 12, now, now));
        when(processingJobService.requestReprocess(ownerId, conflictId))
                .thenThrow(new ProcessingConflictException("A processing job is already active for this document."));
        when(processingJobService.requestReprocess(ownerId, foreignId))
                .thenThrow(new DocumentNotFoundException("Document not found."));

        mvc.perform(post("/api/v1/documents/" + docId + "/reprocess").header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("READY"))
                .andExpect(jsonPath("$.storageKey").doesNotExist());

        mvc.perform(post("/api/v1/documents/" + conflictId + "/reprocess").header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));

        mvc.perform(post("/api/v1/documents/" + foreignId + "/reprocess").header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));

        when(processingJobService.getStatus(ownerId, docId))
                .thenReturn(new ProcessingStatusResponse(docId, DocumentStatus.READY, 12, null, ProcessingJobState.RUNNING, 1, 3, now, null, now));
        when(processingJobService.getStatus(ownerId, foreignId))
                .thenThrow(new DocumentNotFoundException("Document not found."));

        mvc.perform(get("/api/v1/documents/" + docId + "/processing").header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.documentStatus").value("READY"))
                .andExpect(jsonPath("$.jobState").value("RUNNING"))
                .andExpect(jsonPath("$.attempts").value(1))
                .andExpect(jsonPath("$.fencingToken").doesNotExist())
                .andExpect(jsonPath("$.leaseToken").doesNotExist())
                .andExpect(jsonPath("$.storageKey").doesNotExist());

        mvc.perform(get("/api/v1/documents/" + foreignId + "/processing").header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isNotFound());
    }
}

