package com.documind.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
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
import com.documind.processing.ProcessingJobService;
import com.documind.user.UserEntity;
import com.documind.user.UserRepository;
import com.documind.user.UserRole;
import com.documind.user.UserStatus;
import java.io.ByteArrayInputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;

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
class DocumentControllerTest {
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
        UserEntity owner = user(ownerId, UserRole.USER, UserStatus.ACTIVE);
        ownerJwt = jwtService.issueAccessToken(owner);
        when(userRepository.findById(ownerId)).thenReturn(Optional.of(owner));
    }

    @Test
    void rejectsUnauthenticatedRequestsOnAllEndpoints() throws Exception {
        UUID id = UUID.randomUUID();
        mvc.perform(get("/api/v1/documents")).andExpect(status().isUnauthorized())
                .andExpect(header().exists("X-Request-ID"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        mvc.perform(multipart("/api/v1/documents").file(new MockMultipartFile("file", "a.txt", "text/plain", "hi".getBytes())))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/documents/" + id)).andExpect(status().isUnauthorized());
        mvc.perform(patch("/api/v1/documents/" + id).contentType(MediaType.APPLICATION_JSON).content("{\"collectionId\":null}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(delete("/api/v1/documents/" + id)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/documents/" + id + "/content")).andExpect(status().isUnauthorized());
    }

    @Test
    void rejectsDisabledUserWithAccountUnavailable403() throws Exception {
        UUID disabledId = UUID.randomUUID();
        UserEntity disabled = user(disabledId, UserRole.USER, UserStatus.DISABLED);
        String disabledJwt = jwtService.issueAccessToken(disabled);
        when(userRepository.findById(disabledId)).thenReturn(Optional.of(disabled));

        mvc.perform(get("/api/v1/documents").header("Authorization", "Bearer " + disabledJwt))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("ACCOUNT_UNAVAILABLE"));
    }

    @Test
    void uploadsDocumentWithoutExposingStorageKeyAndHandlesErrorStatuses() throws Exception {
        UUID docId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-29T10:00:00Z");
        MockMultipartFile file = new MockMultipartFile("file", "report.pdf", "application/pdf", "%PDF-1.7\nhi".getBytes(StandardCharsets.US_ASCII));
        when(documentService.upload(eq(ownerId), any(), eq(null)))
                .thenReturn(new DocumentResponse(docId, null, null, "report.pdf", DocumentContentValidator.MEDIA_PDF, 11, "a".repeat(64), DocumentStatus.UPLOADED, null, null, now, now))
                .thenThrow(new DuplicateDocumentException("A document with the same content has already been uploaded."))
                .thenThrow(new DocumentTooLargeException("File exceeds the maximum allowed size of 25 MiB."))
                .thenThrow(new MaxUploadSizeExceededException(26_214_400L))
                .thenThrow(new MultipartException("internal apache parser detail /var/tmp/secret"))
                .thenThrow(new UnsupportedDocumentException("File content is not a valid PDF document."));

        mvc.perform(multipart("/api/v1/documents").file(file).header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isCreated())
                .andExpect(header().exists("X-Request-ID"))
                .andExpect(jsonPath("$.id").value(docId.toString()))
                .andExpect(jsonPath("$.status").value("UPLOADED"))
                .andExpect(jsonPath("$.storageKey").doesNotExist());

        mvc.perform(multipart("/api/v1/documents").file(file).header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));

        mvc.perform(multipart("/api/v1/documents").file(file).header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isContentTooLarge())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));

        mvc.perform(multipart("/api/v1/documents").file(file).header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isContentTooLarge())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));

        mvc.perform(multipart("/api/v1/documents").file(file).header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.title").value("Malformed multipart request"))
                .andExpect(jsonPath("$.detail").value("The multipart upload request could not be parsed."))
                .andExpect(content().string(Matchers.not(Matchers.containsString("apache"))))
                .andExpect(content().string(Matchers.not(Matchers.containsString("/var/tmp/secret"))));

        mvc.perform(multipart("/api/v1/documents").file(file).header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @Test
    void doesNotOpenStreamWhenDownloadHeaderConstructionFails() throws Exception {
        UUID docId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-29T10:00:00Z");
        DocumentResponse badMediaType = new DocumentResponse(
                docId, null, null, "broken.pdf", "not a valid media type", 9, "d".repeat(64), DocumentStatus.UPLOADED, null, null, now, now);
        when(documentService.get(ownerId, docId)).thenReturn(badMediaType);

        mvc.perform(get("/api/v1/documents/" + docId + "/content").header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("An unexpected error occurred."));

        verify(documentService, never()).openContent(ownerId, docId);
    }

    @Test
    void patchEnforcesPresenceAwareCollectionIdSemantics() throws Exception {
        UUID docId = UUID.randomUUID();
        UUID colId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-29T10:00:00Z");
        when(documentService.update(eq(ownerId), eq(docId), any(UpdateDocumentRequest.class)))
                .thenReturn(new DocumentResponse(docId, colId, "Specs", "a.pdf", DocumentContentValidator.MEDIA_PDF, 10, "b".repeat(64), DocumentStatus.UPLOADED, null, null, now, now));

        // Missing body -> 400
        mvc.perform(patch("/api/v1/documents/" + docId)
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));

        // Empty object {} -> 400
        mvc.perform(patch("/api/v1/documents/" + docId)
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));

        // Invalid UUID string -> 400
        mvc.perform(patch("/api/v1/documents/" + docId)
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"collectionId\":\"not-a-uuid\"}"))
                .andExpect(status().isBadRequest());

        // Non-string/non-null type -> 400
        mvc.perform(patch("/api/v1/documents/" + docId)
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"collectionId\":123}"))
                .andExpect(status().isBadRequest());

        // Explicit UUID assigns (filename ignored)
        mvc.perform(patch("/api/v1/documents/" + docId)
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"collectionId\":\"" + colId + "\",\"filename\":\"hacked.exe\"}"))
                .andExpect(status().isOk());

        // Explicit null unassigns
        mvc.perform(patch("/api/v1/documents/" + docId)
                        .header("Authorization", "Bearer " + ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"collectionId\":null}"))
                .andExpect(status().isOk());

        ArgumentCaptor<UpdateDocumentRequest> captor = ArgumentCaptor.forClass(UpdateDocumentRequest.class);
        verify(documentService, org.mockito.Mockito.times(2)).update(eq(ownerId), eq(docId), captor.capture());
        assertThat(captor.getAllValues().get(0)).isEqualTo(new UpdateDocumentRequest(colId, true));
        assertThat(captor.getAllValues().get(1)).isEqualTo(new UpdateDocumentRequest(null, true));
    }

    @Test
    void listsGetsDownloadsWithSafeHeadersAndDeletesDocuments() throws Exception {
        UUID docId = UUID.randomUUID();
        UUID otherDocId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-29T10:00:00Z");
        DocumentResponse dto = new DocumentResponse(docId, null, null, "résumé.pdf", DocumentContentValidator.MEDIA_PDF, 9, "c".repeat(64), DocumentStatus.UPLOADED, null, null, now, now);

        when(documentService.list(eq(ownerId), anyInt(), anyInt(), any(), any(), any(), anyBoolean(), any(), any()))
                .thenReturn(new PageResponse<>(List.of(dto), 0, 20, 1, 1));
        when(documentService.get(ownerId, docId)).thenReturn(dto);
        when(documentService.get(ownerId, otherDocId)).thenThrow(new DocumentNotFoundException("Document not found."));
        when(documentService.openContent(ownerId, docId))
                .thenReturn(new DocumentDownload("résumé.pdf", DocumentContentValidator.MEDIA_PDF, 9, new ByteArrayInputStream("%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII))));
        doThrow(new DocumentNotFoundException("Document not found.")).when(documentService).delete(ownerId, otherDocId);

        mvc.perform(get("/api/v1/documents").header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].filename").value("résumé.pdf"))
                .andExpect(jsonPath("$.content[0].storageKey").doesNotExist());

        mvc.perform(get("/api/v1/documents/" + docId).header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isOk());

        mvc.perform(get("/api/v1/documents/" + otherDocId).header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));

        mvc.perform(get("/api/v1/documents/" + docId + "/content").header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isOk())
                .andExpect(content().contentType(DocumentContentValidator.MEDIA_PDF))
                .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, Matchers.containsString("attachment;")))
                .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, Matchers.containsString("filename*=UTF-8''")))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().cachePrivate().getHeaderValue()))
                .andExpect(content().bytes("%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII)));

        mvc.perform(delete("/api/v1/documents/" + docId).header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isNoContent());

        mvc.perform(delete("/api/v1/documents/" + otherDocId).header("Authorization", "Bearer " + ownerJwt))
                .andExpect(status().isNotFound());
    }

    private static UserEntity user(UUID id, UserRole role, UserStatus status) throws Exception {
        UserEntity entity = new UserEntity("alice@example.com", "hash", "Alice", role, status, Instant.now());
        Field f = UserEntity.class.getDeclaredField("id");
        f.setAccessible(true);
        f.set(entity, id);
        return entity;
    }
}

