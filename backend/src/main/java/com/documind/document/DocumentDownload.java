package com.documind.document;

import java.io.InputStream;

/** Internal transfer object for streaming document downloads without exposing storage keys. */
public record DocumentDownload(String filename, String mediaType, long sizeBytes, InputStream content) {}

