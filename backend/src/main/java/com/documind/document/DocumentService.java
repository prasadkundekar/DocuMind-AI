package com.documind.document;

import com.documind.collection.CollectionEntity;
import com.documind.collection.CollectionNotFoundException;
import com.documind.collection.CollectionRepository;
import com.documind.common.InvalidInputException;
import com.documind.common.PageResponse;
import com.documind.processing.ProcessingJobEntity;
import com.documind.processing.ProcessingJobRepository;
import java.io.IOException;
import java.io.InputStream;
import java.sql.SQLException;
import java.time.Clock;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.hibernate.exception.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

@Service
public class DocumentService {
    private static final Logger log = LoggerFactory.getLogger(DocumentService.class);

    public static final int DEFAULT_PAGE_SIZE = 20;
    public static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_SEARCH_CODE_POINTS = 255;

    private static final String DUPLICATE_SHA_CONSTRAINT = "uq_documents_owner_sha256";
    private static final String COLLECTION_FK_CONSTRAINT = "fk_documents_collection_owner";
    private static final String SQLSTATE_UNIQUE_VIOLATION = "23505";
    private static final String SQLSTATE_FK_VIOLATION = "23503";
    private static final Pattern DUPLICATE_SHA_TOKEN =
            Pattern.compile("(?<![a-z0-9_])" + Pattern.quote(DUPLICATE_SHA_CONSTRAINT) + "(?![a-z0-9_])");
    private static final Pattern COLLECTION_FK_TOKEN =
            Pattern.compile("(?<![a-z0-9_])" + Pattern.quote(COLLECTION_FK_CONSTRAINT) + "(?![a-z0-9_])");

    private static final Set<String> ALLOWED_SORT_FIELDS = Set.of("createdAt", "filename", "sizeBytes", "status");
    private static final Set<String> ALLOWED_MEDIA_TYPES = Set.of(
            DocumentContentValidator.MEDIA_PDF,
            DocumentContentValidator.MEDIA_DOCX,
            DocumentContentValidator.MEDIA_TXT);

    private final DocumentRepository documents;
    private final CollectionRepository collections;
    private final ProcessingJobRepository processingJobs;
    private final DocumentStorage storage;
    private final DocumentContentValidator contentValidator;
    private final StorageProperties storageProperties;
    private final TransactionOperations transactions;
    private final Clock clock;

    public DocumentService(
            DocumentRepository documents,
            CollectionRepository collections,
            ProcessingJobRepository processingJobs,
            DocumentStorage storage,
            DocumentContentValidator contentValidator,
            StorageProperties storageProperties,
            TransactionOperations transactions,
            Clock clock) {
        this.documents = documents;
        this.collections = collections;
        this.processingJobs = processingJobs;
        this.storage = storage;
        this.contentValidator = contentValidator;
        this.storageProperties = storageProperties;
        this.transactions = transactions;
        this.clock = clock;
    }

    /**
     * Streams upload into staging, validates actual content, checks duplicates, promotes
     * atomically without overwriting, and inserts the database row in a short transaction.
     * Compensates by deleting the promoted file if the database insert fails.
     */
    public DocumentResponse upload(UUID ownerId, MultipartFile file, UUID collectionId) {
        if (file == null || file.isEmpty()) {
            throw new InvalidInputException("File must not be empty.");
        }

        String rawFilename = file.getOriginalFilename();
        DocumentFilenameValidator.validate(rawFilename);

        String collectionName = null;
        if (collectionId != null) {
            collectionName = requireOwnedCollection(ownerId, collectionId).getName();
        }

        DocumentContentValidator.ValidatedDocument validated;
        String sha256;
        long sizeBytes;
        String storageKey;
        String promotedKey = null;

        try (InputStream uploadStream = file.getInputStream();
                StagedObject staged = storage.stage(uploadStream, storageProperties.maxFileBytes())) {
            validated = contentValidator.validate(staged, rawFilename);
            sha256 = staged.sha256();
            sizeBytes = staged.sizeBytes();

            if (documents.existsByOwnerIdAndSha256(ownerId, sha256)) {
                throw new DuplicateDocumentException("A document with the same content has already been uploaded.");
            }

            YearMonth month = YearMonth.now(clock.withZone(ZoneOffset.UTC));
            storageKey = LocalDocumentStorage.generateStorageKey(
                    ownerId, month.getYear(), month.getMonthValue(), validated.canonicalExtension());
            storage.promote(staged, storageKey);
            promotedKey = storageKey;
        } catch (IOException ex) {
            if (promotedKey != null) {
                compensateDelete(promotedKey);
            }
            throw new StorageException("Failed to read uploaded file.", ex);
        } catch (RuntimeException ex) {
            if (promotedKey != null) {
                compensateDelete(promotedKey);
            }
            throw ex;
        }

        // Persist document metadata and initial PENDING processing job in one short DB transaction.
        try {
            DocumentEntity saved = transactions.execute(status -> {
                var now = clock.instant();
                DocumentEntity entity = new DocumentEntity(
                        ownerId,
                        collectionId,
                        validated.filename(),
                        validated.mediaType(),
                        sizeBytes,
                        sha256,
                        storageKey,
                        DocumentStatus.UPLOADED,
                        now);
                DocumentEntity persisted = documents.saveAndFlush(entity);
                processingJobs.saveAndFlush(ProcessingJobEntity.pending(persisted.getId(), ownerId, now));
                return persisted;
            });
            return DocumentResponse.from(saved, collectionName);
        } catch (DataIntegrityViolationException ex) {
            compensateDelete(storageKey);
            if (matchesConstraint(ex, DUPLICATE_SHA_CONSTRAINT, SQLSTATE_UNIQUE_VIOLATION, DUPLICATE_SHA_TOKEN)) {
                throw new DuplicateDocumentException("A document with the same content has already been uploaded.");
            }
            if (matchesConstraint(ex, COLLECTION_FK_CONSTRAINT, SQLSTATE_FK_VIOLATION, COLLECTION_FK_TOKEN)) {
                throw new CollectionNotFoundException("Collection not found.");
            }
            throw ex;
        } catch (RuntimeException ex) {
            compensateDelete(storageKey);
            throw ex;
        }
    }

    @Transactional(readOnly = true)
    public PageResponse<DocumentResponse> list(
            UUID ownerId,
            int page,
            int size,
            String sortParam,
            String query,
            UUID collectionId,
            boolean unassigned,
            String statusParam,
            String mediaTypeParam) {
        if (unassigned && collectionId != null) {
            throw new InvalidInputException("Cannot combine collectionId and unassigned filters.");
        }

        String normalizedQuery = normalizeSearch(query);
        DocumentStatus status = parseStatus(statusParam);
        String mediaType = parseMediaType(mediaTypeParam);
        Pageable pageable = buildPageable(page, size, sortParam);

        Specification<DocumentEntity> spec = DocumentSpecifications.forOwner(
                ownerId, normalizedQuery, collectionId, unassigned, status, mediaType);
        Page<DocumentEntity> result = documents.findAll(spec, pageable);

        if (result.isEmpty()) {
            return PageResponse.from(result, List.of());
        }

        Map<UUID, String> collectionNames = loadCollectionNames(ownerId, result.getContent());
        List<DocumentResponse> content = result.getContent().stream()
                .map(doc -> DocumentResponse.from(
                        doc,
                        doc.getCollectionId() == null ? null : collectionNames.get(doc.getCollectionId())))
                .toList();
        return PageResponse.from(result, content);
    }

    @Transactional(readOnly = true)
    public DocumentResponse get(UUID ownerId, UUID documentId) {
        DocumentEntity entity = requireOwnedDocument(ownerId, documentId);
        String collectionName = resolveCollectionName(ownerId, entity.getCollectionId());
        return DocumentResponse.from(entity, collectionName);
    }

    @Transactional
    public DocumentResponse update(UUID ownerId, UUID documentId, UpdateDocumentRequest request) {
        if (request == null || !request.collectionIdPresent()) {
            throw new InvalidInputException("collectionId field is required.");
        }

        DocumentEntity entity = requireOwnedDocument(ownerId, documentId);
        UUID targetCollectionId = request.collectionId();

        if (Objects.equals(targetCollectionId, entity.getCollectionId())) {
            String currentCollectionName = resolveCollectionName(ownerId, entity.getCollectionId());
            return DocumentResponse.from(entity, currentCollectionName);
        }

        String nextCollectionName = null;
        if (targetCollectionId != null) {
            nextCollectionName = requireOwnedCollection(ownerId, targetCollectionId).getName();
        }

        entity.assignCollection(targetCollectionId, clock.instant());
        DocumentEntity saved;
        try {
            saved = documents.saveAndFlush(entity);
        } catch (DataIntegrityViolationException ex) {
            if (matchesConstraint(ex, COLLECTION_FK_CONSTRAINT, SQLSTATE_FK_VIOLATION, COLLECTION_FK_TOKEN)) {
                throw new CollectionNotFoundException("Collection not found.");
            }
            throw ex;
        }
        return DocumentResponse.from(saved, nextCollectionName);
    }

    /**
     * Deletes the owned document row inside a transaction and schedules file deletion in
     * {@code afterCommit} so a rolled-back transaction never loses the stored file.
     */
    @Transactional
    public void delete(UUID ownerId, UUID documentId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("Active transaction synchronization is required to delete a document.");
        }
        DocumentEntity entity = requireOwnedDocument(ownerId, documentId);
        String storageKey = entity.getStorageKey();
        documents.delete(entity);
        documents.flush();

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                deleteAfterCommit(documentId, storageKey);
            }
        });
    }

    public DocumentDownload openContent(UUID ownerId, UUID documentId) {
        DocumentEntity entity = transactions.execute(status -> requireOwnedDocument(ownerId, documentId));
        InputStream stream = storage.open(entity.getStorageKey());
        return new DocumentDownload(entity.getFilename(), entity.getMediaType(), entity.getSizeBytes(), stream);
    }

    private DocumentEntity requireOwnedDocument(UUID ownerId, UUID documentId) {
        return documents.findByIdAndOwnerId(documentId, ownerId)
                .orElseThrow(() -> new DocumentNotFoundException("Document not found."));
    }

    private CollectionEntity requireOwnedCollection(UUID ownerId, UUID collectionId) {
        return collections.findByIdAndOwnerId(collectionId, ownerId)
                .orElseThrow(() -> new CollectionNotFoundException("Collection not found."));
    }

    private String resolveCollectionName(UUID ownerId, UUID collectionId) {
        if (collectionId == null) {
            return null;
        }
        return collections.findByIdAndOwnerId(collectionId, ownerId)
                .map(CollectionEntity::getName)
                .orElse(null);
    }

    private Map<UUID, String> loadCollectionNames(UUID ownerId, List<DocumentEntity> pageDocs) {
        Set<UUID> ids = pageDocs.stream()
                .map(DocumentEntity::getCollectionId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<UUID, String> names = new HashMap<>(ids.size());
        for (CollectionEntity c : collections.findAllByOwnerIdAndIdIn(ownerId, ids)) {
            names.put(c.getId(), c.getName());
        }
        return names;
    }

    private void compensateDelete(String storageKey) {
        try {
            storage.delete(storageKey);
        } catch (RuntimeException cleanupEx) {
            log.error("Failed to compensate promoted file after DB failure; reconciliation required", cleanupEx);
        }
    }

    private void deleteAfterCommit(UUID documentId, String storageKey) {
        try {
            storage.delete(storageKey);
        } catch (RuntimeException cleanupEx) {
            log.error(
                    "Failed to delete stored file after document deletion for documentId={}; reconciliation required",
                    documentId,
                    cleanupEx);
        }
    }

    private static String normalizeSearch(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.codePointCount(0, trimmed.length()) > MAX_SEARCH_CODE_POINTS) {
            throw new InvalidInputException("Search query must be at most " + MAX_SEARCH_CODE_POINTS + " characters.");
        }
        return trimmed;
    }

    private static DocumentStatus parseStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return DocumentStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new InvalidInputException("Unsupported document status filter.");
        }
    }

    private static String parseMediaType(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_MEDIA_TYPES.contains(trimmed)) {
            throw new InvalidInputException("Unsupported media type filter.");
        }
        return trimmed;
    }

    private static Pageable buildPageable(int page, int size, String sortParam) {
        if (page < 0) {
            throw new InvalidInputException("Page index must be zero or greater.");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new InvalidInputException("Page size must be between 1 and " + MAX_PAGE_SIZE + ".");
        }
        String raw = (sortParam == null || sortParam.isBlank()) ? "createdAt,desc" : sortParam.trim();
        String[] parts = raw.split(",", -1);
        if (parts.length > 2) {
            throw new InvalidInputException("Invalid sort parameter.");
        }
        String field = parts[0].trim();
        if (!ALLOWED_SORT_FIELDS.contains(field)) {
            throw new InvalidInputException("Unsupported sort field.");
        }
        Sort.Direction direction = Sort.Direction.DESC;
        if (parts.length == 2) {
            String dir = parts[1].trim().toLowerCase(Locale.ROOT);
            direction = switch (dir) {
                case "asc" -> Sort.Direction.ASC;
                case "desc" -> Sort.Direction.DESC;
                default -> throw new InvalidInputException("Sort direction must be 'asc' or 'desc'.");
            };
        }
        return PageRequest.of(page, size, Sort.by(direction, field));
    }

    static boolean matchesConstraint(
            Throwable error, String expectedConstraint, String expectedSqlState, Pattern fallbackToken) {
        boolean sawHibernateConstraint = false;
        boolean sawSqlState = false;
        boolean sqlStateMatched = false;

        Throwable current = error;
        while (current != null) {
            if (current instanceof ConstraintViolationException cve) {
                sawHibernateConstraint = true;
                String sqlState = cve.getSQLState();
                if (sqlState != null && !sqlState.isBlank()) {
                    sawSqlState = true;
                    if (!expectedSqlState.equals(sqlState)) {
                        return false;
                    }
                    sqlStateMatched = true;
                }
                String actualName = normalizeConstraintName(cve.getConstraintName());
                if (actualName != null) {
                    return expectedConstraint.equalsIgnoreCase(actualName);
                }
            } else if (current instanceof SQLException sqlEx) {
                String sqlState = sqlEx.getSQLState();
                if (sqlState != null && !sqlState.isBlank()) {
                    sawSqlState = true;
                    if (expectedSqlState.equals(sqlState)) {
                        sqlStateMatched = true;
                    }
                }
            }
            current = current.getCause();
        }

        if (sawSqlState && !sqlStateMatched) {
            return false;
        }
        if (sawHibernateConstraint && !sqlStateMatched) {
            return false;
        }

        // Conservative fallback for drivers or exceptions without structured constraint metadata.
        current = error;
        while (current != null) {
            String message = current.getMessage();
            if (message != null && fallbackToken.matcher(message.toLowerCase(Locale.ROOT)).find()) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static String normalizeConstraintName(String rawName) {
        if (rawName == null) {
            return null;
        }
        String trimmed = rawName.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        int lastDot = trimmed.lastIndexOf('.');
        String unqualified = lastDot >= 0 ? trimmed.substring(lastDot + 1) : trimmed;
        String unquoted = unqualified.replace("\"", "").trim();
        return unquoted.isEmpty() ? null : unquoted;
    }
}

