package com.documind.document;

public class StorageObjectAlreadyExistsException extends StorageException {
    public StorageObjectAlreadyExistsException(String message) {
        super(message);
    }

    public StorageObjectAlreadyExistsException(String message, Throwable cause) {
        super(message, cause);
    }
}

