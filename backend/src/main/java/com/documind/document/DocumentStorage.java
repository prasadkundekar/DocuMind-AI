package com.documind.document;

import java.io.InputStream;

/**
 * Storage abstraction independent of local filesystem or cloud object storage.
 * No local filesystem paths are exposed through this interface.
 */
public interface DocumentStorage {
    /**
     * Streams content into temporary staging while enforcing {@code maxBytes} mid-stream and
     * computing its lowercase 64-character SHA-256 hex digest.
     */
    StagedObject stage(InputStream content, long maxBytes);

    /**
     * Atomically promotes a validated staged object to the given opaque storage key without ever
     * overwriting an existing object. Updates {@code staged.isPromoted()} only after promotion succeeds.
     */
    void promote(StagedObject staged, String storageKey);

    /** Opens a streaming handle to a promoted object. Caller must close the stream. */
    InputStream open(String storageKey);

    /** Idempotent delete of a promoted object (succeeds quietly if already absent). */
    void delete(String storageKey);

    /** Idempotent discard of an unpromoted staged object. */
    void discard(StagedObject staged);
}

