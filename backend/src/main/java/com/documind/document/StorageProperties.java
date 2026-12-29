package com.documind.document;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Storage configuration bound from {@code documind.storage.*}. */
@ConfigurationProperties(prefix = "documind.storage")
public record StorageProperties(String rootPath, long maxFileBytes) {
    public static final long DEFAULT_MAX_FILE_BYTES = 26_214_400L; // 25 MiB

    public StorageProperties {
        if (rootPath == null || rootPath.isBlank()) {
            throw new IllegalStateException("documind.storage.root-path must not be blank.");
        }
        if (maxFileBytes <= 0 || maxFileBytes > DEFAULT_MAX_FILE_BYTES) {
            throw new IllegalStateException(
                    "documind.storage.max-file-bytes must be between 1 and " + DEFAULT_MAX_FILE_BYTES + ".");
        }
    }
}

