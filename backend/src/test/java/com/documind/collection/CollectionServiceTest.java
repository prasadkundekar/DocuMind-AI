package com.documind.collection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.documind.common.InvalidInputException;
import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

class CollectionServiceTest {
    private static final Instant T0 = Instant.parse("2026-12-29T10:00:00Z");
    private static final Instant T1 = Instant.parse("2026-12-29T11:00:00Z");

    private CollectionRepository repository;
    private CollectionService service;
    private UUID ownerId;
    private UUID otherUserId;

    @BeforeEach
    void setUp() {
        repository = mock(CollectionRepository.class);
        service = new CollectionService(repository, Clock.fixed(T0, ZoneOffset.UTC));
        ownerId = UUID.randomUUID();
        otherUserId = UUID.randomUUID();
    }

    @Test
    void createsCollectionWithTrimmedNameZeroCountAndClockTimestamps() {
        when(repository.existsByOwnerIdAndNameIgnoreCase(ownerId, "Research")).thenReturn(false);
        when(repository.saveAndFlush(any(CollectionEntity.class))).thenAnswer(inv -> {
            CollectionEntity entity = inv.getArgument(0);
            setId(entity, UUID.randomUUID());
            return entity;
        });

        CollectionResponse created = service.create(ownerId, new CreateCollectionRequest("  Research  ", "  Papers  "));

        assertThat(created.id()).isNotNull();
        assertThat(created.name()).isEqualTo("Research");
        assertThat(created.description()).isEqualTo("Papers");
        assertThat(created.documentCount()).isZero();
        assertThat(created.createdAt()).isEqualTo(T0);
        assertThat(created.updatedAt()).isEqualTo(T0);
        verify(repository, never()).countDocumentsByCollectionIds(any(), any());
    }

    @Test
    void normalizesBlankDescriptionToNullAndEnforcesUnicodeCodePointLimits() {
        when(repository.existsByOwnerIdAndNameIgnoreCase(any(), any())).thenReturn(false);
        when(repository.saveAndFlush(any(CollectionEntity.class))).thenAnswer(inv -> {
            CollectionEntity entity = inv.getArgument(0);
            setId(entity, UUID.randomUUID());
            return entity;
        });

        String name100Emojis = "\uD83D\uDCDA".repeat(100);
        String desc500Emojis = "\uD83D\uDCDD".repeat(500);
        CollectionResponse ok = service.create(ownerId, new CreateCollectionRequest(name100Emojis, desc500Emojis));
        assertThat(ok.name()).isEqualTo(name100Emojis);
        assertThat(ok.description()).isEqualTo(desc500Emojis);

        CollectionResponse blankDesc = service.create(ownerId, new CreateCollectionRequest("Notes", "   "));
        assertThat(blankDesc.description()).isNull();

        assertThatThrownBy(() -> service.create(ownerId, new CreateCollectionRequest("   ", null)))
                .isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> service.create(ownerId, new CreateCollectionRequest("\uD83D\uDCDA".repeat(101), null)))
                .isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> service.create(ownerId, new CreateCollectionRequest("Ok", "\uD83D\uDCDD".repeat(501))))
                .isInstanceOf(InvalidInputException.class);
    }

    @Test
    void rejectsDuplicateCaseInsensitiveNameAndTranslatesOnlyNameUniqueConstraint() {
        when(repository.existsByOwnerIdAndNameIgnoreCase(ownerId, "research")).thenReturn(true);
        assertThatThrownBy(() -> service.create(ownerId, new CreateCollectionRequest("research", null)))
                .isInstanceOf(CollectionAlreadyExistsException.class);

        when(repository.existsByOwnerIdAndNameIgnoreCase(ownerId, "Race")).thenReturn(false);
        when(repository.saveAndFlush(any(CollectionEntity.class)))
                .thenThrow(new DataIntegrityViolationException("violates unique index \"uq_collections_owner_name_lower\""))
                .thenThrow(new DataIntegrityViolationException("violates check constraint \"chk_collections_description_len\""));

        assertThatThrownBy(() -> service.create(ownerId, new CreateCollectionRequest("Race", null)))
                .isInstanceOf(CollectionAlreadyExistsException.class);
        assertThatThrownBy(() -> service.create(ownerId, new CreateCollectionRequest("Race", null)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void listsCollectionsWithSingleGroupedCountQueryNoNPlusOne() throws Exception {
        CollectionEntity c1 = collection(ownerId, "Alpha", "First", T0);
        CollectionEntity c2 = collection(ownerId, "Beta", null, T0);
        CollectionEntity c3 = collection(ownerId, "Gamma", null, T0);

        when(repository.findAllByOwnerId(eq(ownerId), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(c1, c2, c3)));
        when(repository.countDocumentsByCollectionIds(eq(ownerId), eq(List.of(c1.getId(), c2.getId(), c3.getId()))))
                .thenReturn(List.of(countRow(c1.getId(), 5L), countRow(c3.getId(), 2L)));

        var page = service.list(ownerId, 0, 20, "name,asc");

        assertThat(page.totalElements()).isEqualTo(3);
        assertThat(page.content()).extracting(CollectionResponse::documentCount).containsExactly(5L, 0L, 2L);
        verify(repository, times(1)).countDocumentsByCollectionIds(eq(ownerId), any());
    }

    @Test
    void skipsCountQueryWhenCollectionPageIsEmpty() {
        when(repository.findAllByOwnerId(eq(ownerId), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of()));

        var page = service.list(ownerId, 0, 20, "createdAt,desc");

        assertThat(page.content()).isEmpty();
        verify(repository, never()).countDocumentsByCollectionIds(any(), any());
    }

    @Test
    void rejectsInvalidPaginationAndSortParameters() {
        assertThatThrownBy(() -> service.list(ownerId, -1, 20, "name,asc"))
                .isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> service.list(ownerId, 0, 0, "name,asc"))
                .isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> service.list(ownerId, 0, 101, "name,asc"))
                .isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> service.list(ownerId, 0, 20, "ownerId,asc"))
                .isInstanceOf(InvalidInputException.class);
        assertThatThrownBy(() -> service.list(ownerId, 0, 20, "name,sideways"))
                .isInstanceOf(InvalidInputException.class);
    }

    @Test
    void getsOwnedCollectionAndReturnsNotFoundForOtherUser() throws Exception {
        CollectionEntity c1 = collection(ownerId, "Private", "Secret", T0);
        when(repository.findByIdAndOwnerId(c1.getId(), ownerId)).thenReturn(Optional.of(c1));
        when(repository.findByIdAndOwnerId(c1.getId(), otherUserId)).thenReturn(Optional.empty());
        when(repository.countDocumentsByCollectionIds(ownerId, List.of(c1.getId())))
                .thenReturn(List.of(countRow(c1.getId(), 3L)));

        CollectionResponse found = service.get(ownerId, c1.getId());
        assertThat(found.name()).isEqualTo("Private");
        assertThat(found.documentCount()).isEqualTo(3L);

        assertThatThrownBy(() -> service.get(otherUserId, c1.getId()))
                .isInstanceOf(CollectionNotFoundException.class);
    }

    @Test
    void updatesNameAndDescriptionMaintainsTimestampsAndChecksDuplicates() throws Exception {
        CollectionService laterService = new CollectionService(repository, Clock.fixed(T1, ZoneOffset.UTC));
        CollectionEntity existing = collection(ownerId, "Old Name", "Old Desc", T0);

        when(repository.findByIdAndOwnerId(existing.getId(), ownerId)).thenReturn(Optional.of(existing));
        when(repository.existsByOwnerIdAndNameIgnoreCaseAndIdNot(ownerId, "New Name", existing.getId()))
                .thenReturn(false);
        when(repository.saveAndFlush(existing)).thenReturn(existing);
        when(repository.countDocumentsByCollectionIds(ownerId, List.of(existing.getId())))
                .thenReturn(List.of(countRow(existing.getId(), 4L)));

        CollectionResponse updated = laterService.update(
                ownerId, existing.getId(), new UpdateCollectionRequest("  New Name  ", "Updated Desc"));

        assertThat(updated.name()).isEqualTo("New Name");
        assertThat(updated.description()).isEqualTo("Updated Desc");
        assertThat(updated.documentCount()).isEqualTo(4L);
        assertThat(updated.createdAt()).isEqualTo(T0);
        assertThat(updated.updatedAt()).isEqualTo(T1);

        // Renaming to same name with different casing should succeed without duplicate error.
        laterService.update(ownerId, existing.getId(), new UpdateCollectionRequest("new name", "   "));
        assertThat(existing.getDescription()).isNull();

        // Renaming to another existing collection's name -> 409 conflict.
        when(repository.existsByOwnerIdAndNameIgnoreCaseAndIdNot(ownerId, "Taken", existing.getId()))
                .thenReturn(true);
        assertThatThrownBy(() -> laterService.update(
                ownerId, existing.getId(), new UpdateCollectionRequest("Taken", null)))
                .isInstanceOf(CollectionAlreadyExistsException.class);
    }

    @Test
    void emptyPatchAndIdenticalSelfRenameDoNotWriteOrChangeUpdatedAt() throws Exception {
        CollectionService laterService = new CollectionService(repository, Clock.fixed(T1, ZoneOffset.UTC));
        CollectionEntity existing = collection(ownerId, "Docs", "Keep me", T0);

        when(repository.findByIdAndOwnerId(existing.getId(), ownerId)).thenReturn(Optional.of(existing));
        when(repository.countDocumentsByCollectionIds(ownerId, List.of(existing.getId())))
                .thenReturn(List.of(countRow(existing.getId(), 2L)));

        // Empty PATCH {}
        CollectionResponse unchanged = laterService.update(ownerId, existing.getId(), new UpdateCollectionRequest(null, null));
        assertThat(unchanged.name()).isEqualTo("Docs");
        assertThat(unchanged.description()).isEqualTo("Keep me");
        assertThat(unchanged.updatedAt()).isEqualTo(T0);

        // Identical name (trimmed) with null description
        CollectionResponse sameName = laterService.update(ownerId, existing.getId(), new UpdateCollectionRequest("  Docs  ", null));
        assertThat(sameName.description()).isEqualTo("Keep me");
        assertThat(sameName.updatedAt()).isEqualTo(T0);

        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    void realDescriptionChangeUpdatesEntityAndPreservesName() throws Exception {
        CollectionService laterService = new CollectionService(repository, Clock.fixed(T1, ZoneOffset.UTC));
        CollectionEntity existing = collection(ownerId, "Docs", "Old", T0);

        when(repository.findByIdAndOwnerId(existing.getId(), ownerId)).thenReturn(Optional.of(existing));
        when(repository.saveAndFlush(existing)).thenReturn(existing);
        when(repository.countDocumentsByCollectionIds(ownerId, List.of(existing.getId())))
                .thenReturn(List.of(countRow(existing.getId(), 1L)));

        CollectionResponse updated = laterService.update(ownerId, existing.getId(), new UpdateCollectionRequest(null, "  New desc  "));
        assertThat(updated.name()).isEqualTo("Docs");
        assertThat(updated.description()).isEqualTo("New desc");
        assertThat(updated.createdAt()).isEqualTo(T0);
        assertThat(updated.updatedAt()).isEqualTo(T1);
        verify(repository, times(1)).saveAndFlush(existing);
    }

    @Test
    void updateTranslatesOnlyNameUniqueConstraintAndRethrowsUnrelatedIntegrityErrors() throws Exception {
        CollectionEntity existing = collection(ownerId, "Alpha", null, T0);
        when(repository.findByIdAndOwnerId(existing.getId(), ownerId)).thenReturn(Optional.of(existing));
        when(repository.existsByOwnerIdAndNameIgnoreCaseAndIdNot(eq(ownerId), any(), eq(existing.getId())))
                .thenReturn(false);
        when(repository.saveAndFlush(existing))
                .thenThrow(new DataIntegrityViolationException("violates unique index \"uq_collections_owner_name_lower\""))
                .thenThrow(new DataIntegrityViolationException("violates check constraint \"chk_collections_description_len\""));

        assertThatThrownBy(() -> service.update(ownerId, existing.getId(), new UpdateCollectionRequest("Beta", null)))
                .isInstanceOf(CollectionAlreadyExistsException.class);
        assertThatThrownBy(() -> service.update(ownerId, existing.getId(), new UpdateCollectionRequest("Gamma", null)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void deletesOnlyOwnedCollectionWithoutTouchingDocuments() throws Exception {
        CollectionEntity existing = collection(ownerId, "Temp", null, T0);
        when(repository.findByIdAndOwnerId(existing.getId(), ownerId)).thenReturn(Optional.of(existing));
        when(repository.findByIdAndOwnerId(existing.getId(), otherUserId)).thenReturn(Optional.empty());

        service.delete(ownerId, existing.getId());
        ArgumentCaptor<CollectionEntity> captor = ArgumentCaptor.forClass(CollectionEntity.class);
        verify(repository).delete(captor.capture());
        assertThat(captor.getValue().getId()).isEqualTo(existing.getId());

        // Cross-user delete must fail with 404 (not delete).
        assertThatThrownBy(() -> service.delete(otherUserId, existing.getId()))
                .isInstanceOf(CollectionNotFoundException.class);
        verify(repository, times(1)).delete(any());
    }

    private static CollectionEntity collection(UUID ownerId, String name, String desc, Instant now) throws Exception {
        CollectionEntity entity = new CollectionEntity(ownerId, name, desc, now);
        setId(entity, UUID.randomUUID());
        return entity;
    }

    private static void setId(CollectionEntity entity, UUID id) throws Exception {
        Field f = CollectionEntity.class.getDeclaredField("id");
        f.setAccessible(true);
        f.set(entity, id);
    }

    private static CollectionRepository.CollectionDocumentCount countRow(UUID id, long count) {
        return new CollectionRepository.CollectionDocumentCount() {
            @Override public UUID getCollectionId() { return id; }
            @Override public long getDocumentCount() { return count; }
        };
    }
}

