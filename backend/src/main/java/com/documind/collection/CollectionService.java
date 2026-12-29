package com.documind.collection;

import com.documind.common.InvalidInputException;
import com.documind.common.PageResponse;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CollectionService {
    public static final int MAX_NAME_CODE_POINTS = 100;
    public static final int MAX_DESCRIPTION_CODE_POINTS = 500;
    public static final int DEFAULT_PAGE_SIZE = 20;
    public static final int MAX_PAGE_SIZE = 100;

    private static final String NAME_UNIQUE_CONSTRAINT = "uq_collections_owner_name_lower";
    private static final Set<String> ALLOWED_SORT_FIELDS = Set.of("name", "createdAt", "updatedAt");

    private final CollectionRepository collections;
    private final Clock clock;

    public CollectionService(CollectionRepository collections, Clock clock) {
        this.collections = collections;
        this.clock = clock;
    }

    @Transactional
    public CollectionResponse create(UUID ownerId, CreateCollectionRequest request) {
        String name = normalizeAndValidateName(request.name());
        String description = normalizeAndValidateDescription(request.description());

        if (collections.existsByOwnerIdAndNameIgnoreCase(ownerId, name)) {
            throw new CollectionAlreadyExistsException("A collection with this name already exists.");
        }

        CollectionEntity entity = new CollectionEntity(ownerId, name, description, clock.instant());
        CollectionEntity saved;
        try {
            saved = collections.saveAndFlush(entity);
        } catch (DataIntegrityViolationException ex) {
            if (isNameUniqueViolation(ex)) {
                throw new CollectionAlreadyExistsException("A collection with this name already exists.");
            }
            throw ex;
        }
        return CollectionResponse.from(saved, 0L);
    }

    @Transactional(readOnly = true)
    public PageResponse<CollectionResponse> list(UUID ownerId, int page, int size, String sortParam) {
        Pageable pageable = buildPageable(page, size, sortParam);
        Page<CollectionEntity> result = collections.findAllByOwnerId(ownerId, pageable);

        if (result.isEmpty()) {
            return PageResponse.from(result, List.of());
        }

        List<UUID> ids = result.getContent().stream().map(CollectionEntity::getId).toList();
        Map<UUID, Long> counts = loadDocumentCounts(ownerId, ids);

        List<CollectionResponse> content = result.getContent().stream()
                .map(c -> CollectionResponse.from(c, counts.getOrDefault(c.getId(), 0L)))
                .toList();
        return PageResponse.from(result, content);
    }

    @Transactional(readOnly = true)
    public CollectionResponse get(UUID ownerId, UUID collectionId) {
        CollectionEntity entity = requireOwned(ownerId, collectionId);
        Map<UUID, Long> counts = loadDocumentCounts(ownerId, List.of(entity.getId()));
        return CollectionResponse.from(entity, counts.getOrDefault(entity.getId(), 0L));
    }

    @Transactional
    public CollectionResponse update(UUID ownerId, UUID collectionId, UpdateCollectionRequest request) {
        CollectionEntity entity = requireOwned(ownerId, collectionId);

        String nextName = request.name() != null
                ? normalizeAndValidateName(request.name())
                : entity.getName();
        String nextDescription = request.description() != null
                ? normalizeAndValidateDescription(request.description())
                : entity.getDescription();

        if (Objects.equals(nextName, entity.getName())
                && Objects.equals(nextDescription, entity.getDescription())) {
            Map<UUID, Long> counts = loadDocumentCounts(ownerId, List.of(entity.getId()));
            return CollectionResponse.from(entity, counts.getOrDefault(entity.getId(), 0L));
        }

        if (!nextName.equalsIgnoreCase(entity.getName())
                && collections.existsByOwnerIdAndNameIgnoreCaseAndIdNot(ownerId, nextName, collectionId)) {
            throw new CollectionAlreadyExistsException("A collection with this name already exists.");
        }

        entity.update(nextName, nextDescription, clock.instant());
        CollectionEntity saved;
        try {
            saved = collections.saveAndFlush(entity);
        } catch (DataIntegrityViolationException ex) {
            if (isNameUniqueViolation(ex)) {
                throw new CollectionAlreadyExistsException("A collection with this name already exists.");
            }
            throw ex;
        }

        Map<UUID, Long> counts = loadDocumentCounts(ownerId, List.of(saved.getId()));
        return CollectionResponse.from(saved, counts.getOrDefault(saved.getId(), 0L));
    }

    /**
     * Deletes the collection row owned by {@code ownerId}. Per V3 migration
     * ({@code ON DELETE SET NULL (collection_id)}), associated documents remain intact and
     * unassigned with their {@code owner_id} preserved.
     */
    @Transactional
    public void delete(UUID ownerId, UUID collectionId) {
        CollectionEntity entity = requireOwned(ownerId, collectionId);
        collections.delete(entity);
    }

    private CollectionEntity requireOwned(UUID ownerId, UUID collectionId) {
        return collections.findByIdAndOwnerId(collectionId, ownerId)
                .orElseThrow(() -> new CollectionNotFoundException("Collection not found."));
    }

    private Map<UUID, Long> loadDocumentCounts(UUID ownerId, List<UUID> collectionIds) {
        if (collectionIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Long> counts = new HashMap<>(collectionIds.size());
        for (CollectionRepository.CollectionDocumentCount row :
                collections.countDocumentsByCollectionIds(ownerId, collectionIds)) {
            counts.put(row.getCollectionId(), row.getDocumentCount());
        }
        return counts;
    }

    private static Pageable buildPageable(int page, int size, String sortParam) {
        if (page < 0) {
            throw new InvalidInputException("Page index must be zero or greater.");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new InvalidInputException("Page size must be between 1 and " + MAX_PAGE_SIZE + ".");
        }
        String raw = (sortParam == null || sortParam.isBlank()) ? "name,asc" : sortParam.trim();
        String[] parts = raw.split(",", -1);
        if (parts.length > 2) {
            throw new InvalidInputException("Invalid sort parameter.");
        }
        String field = parts[0].trim();
        if (!ALLOWED_SORT_FIELDS.contains(field)) {
            throw new InvalidInputException("Unsupported sort field.");
        }
        Sort.Direction direction = Sort.Direction.ASC;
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

    private static String normalizeAndValidateName(String rawName) {
        if (rawName == null) {
            throw new InvalidInputException("Collection name is required.");
        }
        String trimmed = rawName.strip();
        if (trimmed.isEmpty()) {
            throw new InvalidInputException("Collection name is required.");
        }
        int codePoints = trimmed.codePointCount(0, trimmed.length());
        if (codePoints > MAX_NAME_CODE_POINTS) {
            throw new InvalidInputException("Collection name must be at most " + MAX_NAME_CODE_POINTS + " characters.");
        }
        return trimmed;
    }

    private static String normalizeAndValidateDescription(String rawDescription) {
        if (rawDescription == null) {
            return null;
        }
        String trimmed = rawDescription.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        int codePoints = trimmed.codePointCount(0, trimmed.length());
        if (codePoints > MAX_DESCRIPTION_CODE_POINTS) {
            throw new InvalidInputException(
                    "Description must be at most " + MAX_DESCRIPTION_CODE_POINTS + " characters.");
        }
        return trimmed;
    }

    private static boolean isNameUniqueViolation(Throwable error) {
        Throwable current = error;
        while (current != null) {
            String message = current.getMessage();
            if (message != null && message.toLowerCase(Locale.ROOT).contains(NAME_UNIQUE_CONSTRAINT)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}

