package com.documind.document;

import java.io.InputStream;
import java.util.List;

/**
 * Storage-agnostic handle for a streamed, unpromoted document upload.
 *
 * <p>Closing an unpromoted staged object discards its temporary data. Closing an object that has
 * already been promoted is a no-op and never deletes the promoted object. Local filesystem paths
 * are intentionally never exposed by this interface.
 */
public interface StagedObject extends AutoCloseable {
    String stagingId();

    long sizeBytes();

    String sha256();

    boolean isPromoted();

    /** Opens a fresh sequential stream over the staged content. Caller must close the stream. */
    InputStream openStream();

    /**
     * Opens the staged content as a central-directory ZIP archive without extracting entries to
     * disk and without exposing any underlying file path. Enumeration aborts immediately if the
     * entry count exceeds {@code maxEntries}.
     */
    void inspectArchive(int maxEntries, ArchiveInspector inspector);

    @Override
    void close();

    @FunctionalInterface
    interface ArchiveInspector {
        void inspect(ArchiveView archive);
    }

    interface ArchiveView {
        List<ArchiveEntryInfo> entries();

        InputStream openEntry(ArchiveEntryInfo entry);
    }

    record ArchiveEntryInfo(String name, long compressedSize, long declaredUncompressedSize, boolean directory) {}
}
