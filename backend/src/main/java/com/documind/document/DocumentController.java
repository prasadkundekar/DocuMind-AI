package com.documind.document;

import com.documind.common.InvalidInputException;
import com.documind.common.PageResponse;
import com.documind.processing.ProcessingJobService;
import com.documind.processing.ProcessingStatusResponse;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/documents")
@PreAuthorize("hasAnyRole('USER','ADMIN')")
class DocumentController {
    private static final Logger log = LoggerFactory.getLogger(DocumentController.class);
    private final DocumentService documents;
    private final ProcessingJobService processingJobs;

    DocumentController(DocumentService documents, ProcessingJobService processingJobs) {
        this.documents = documents;
        this.processingJobs = processingJobs;
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<DocumentResponse> upload(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "collectionId", required = false) UUID collectionId) {
        DocumentResponse created = documents.upload(ownerId(jwt), file, collectionId);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @GetMapping
    PageResponse<DocumentResponse> list(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "createdAt,desc") String sort,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) UUID collectionId,
            @RequestParam(defaultValue = "false") boolean unassigned,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String mediaType) {
        return documents.list(ownerId(jwt), page, size, sort, q, collectionId, unassigned, status, mediaType);
    }

    @GetMapping("/{id}")
    DocumentResponse get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return documents.get(ownerId(jwt), id);
    }

    /**
     * Presence-aware PATCH: {@code {"collectionId":"<uuid>"}} assigns, {@code {"collectionId":null}}
     * unassigns, and missing body or {@code {}} returns HTTP 400. Filenames are immutable.
     */
    @PatchMapping("/{id}")
    DocumentResponse update(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID id,
            @RequestBody(required = false) JsonNode body) {
        UpdateDocumentRequest request = parseUpdateRequest(body);
        return documents.update(ownerId(jwt), id, request);
    }

    @DeleteMapping("/{id}")
    ResponseEntity<Void> delete(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        documents.delete(ownerId(jwt), id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/reprocess")
    ResponseEntity<DocumentResponse> reprocess(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(processingJobs.requestReprocess(ownerId(jwt), id));
    }

    @GetMapping("/{id}/processing")
    ProcessingStatusResponse processingStatus(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return processingJobs.getStatus(ownerId(jwt), id);
    }

    @GetMapping("/{id}/content")
    ResponseEntity<InputStreamResource> download(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        UUID currentOwnerId = ownerId(jwt);
        DocumentResponse metadata = documents.get(currentOwnerId, id);
        MediaType mediaType = MediaType.parseMediaType(metadata.mediaType());
        ContentDisposition disposition = ContentDisposition.attachment()
                .filename(metadata.filename(), StandardCharsets.UTF_8)
                .build();

        DocumentDownload download = documents.openContent(currentOwnerId, id);
        InputStream stream = download.content();
        try {
            return ResponseEntity.ok()
                    .contentType(mediaType)
                    .contentLength(download.sizeBytes())
                    .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                    .header("X-Content-Type-Options", "nosniff")
                    .cacheControl(CacheControl.noStore().cachePrivate())
                    .body(new InputStreamResource(stream));
        } catch (RuntimeException ex) {
            closeQuietly(stream, ex);
            throw ex;
        }
    }

    private static void closeQuietly(InputStream stream, RuntimeException primary) {
        if (stream == null) {
            return;
        }
        try {
            stream.close();
        } catch (IOException closeEx) {
            log.warn("Failed to close document download stream after response assembly error", closeEx);
            primary.addSuppressed(closeEx);
        }
    }

    private static UpdateDocumentRequest parseUpdateRequest(JsonNode body) {
        if (body == null || !body.isObject() || !body.has("collectionId")) {
            throw new InvalidInputException("collectionId field is required.");
        }
        JsonNode node = body.get("collectionId");
        if (node == null || node.isNull()) {
            return new UpdateDocumentRequest(null, true);
        }
        if (!node.isString()) {
            throw new InvalidInputException("collectionId must be a valid UUID or null.");
        }
        try {
            return new UpdateDocumentRequest(UUID.fromString(node.asString().trim()), true);
        } catch (IllegalArgumentException ex) {
            throw new InvalidInputException("collectionId must be a valid UUID or null.");
        }
    }

    private static UUID ownerId(Jwt jwt) {
        return UUID.fromString(jwt.getSubject());
    }
}

