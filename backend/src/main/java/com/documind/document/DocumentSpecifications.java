package com.documind.document;

import jakarta.persistence.criteria.Predicate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.data.jpa.domain.Specification;

/** Builds strictly owner-scoped JPA Specifications for document library queries. */
public final class DocumentSpecifications {
    private DocumentSpecifications() {}

    public static Specification<DocumentEntity> forOwner(
            UUID ownerId,
            String search,
            UUID collectionId,
            boolean unassigned,
            DocumentStatus status,
            String mediaType) {
        return (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get("ownerId"), ownerId));

            if (search != null && !search.isEmpty()) {
                String pattern = "%" + escapeLike(search.toLowerCase(Locale.ROOT)) + "%";
                predicates.add(cb.like(cb.lower(root.get("filename")), pattern, '\\'));
            }
            if (unassigned) {
                predicates.add(cb.isNull(root.get("collectionId")));
            } else if (collectionId != null) {
                predicates.add(cb.equal(root.get("collectionId"), collectionId));
            }
            if (status != null) {
                predicates.add(cb.equal(root.get("status"), status));
            }
            if (mediaType != null && !mediaType.isEmpty()) {
                predicates.add(cb.equal(root.get("mediaType"), mediaType));
            }
            return cb.and(predicates.toArray(Predicate[]::new));
        };
    }

    static String escapeLike(String value) {
        return value
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }
}

