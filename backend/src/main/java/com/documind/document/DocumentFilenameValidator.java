package com.documind.document;

import com.documind.common.InvalidInputException;
import java.util.Locale;
import java.util.Map;

/**
 * Strict filename validator that rejects invalid filenames instead of silently truncating or
 * rewriting them. Length is enforced in Unicode code points to match PostgreSQL {@code char_length()}.
 */
public final class DocumentFilenameValidator {
    public static final int MAX_CODE_POINTS = 255;

    private static final Map<String, String> SUPPORTED_EXTENSIONS = Map.of(
            "pdf", "application/pdf",
            "docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "txt", "text/plain");

    private DocumentFilenameValidator() {}

    public record ValidatedFilename(String filename, String extension, String expectedMediaType) {}

    public static ValidatedFilename validate(String rawFilename) {
        if (rawFilename == null) {
            throw new InvalidInputException("Filename is required.");
        }
        String trimmed = rawFilename.strip();
        if (trimmed.isEmpty()) {
            throw new InvalidInputException("Filename is required.");
        }
        int codePointCount = trimmed.codePointCount(0, trimmed.length());
        if (codePointCount > MAX_CODE_POINTS) {
            throw new InvalidInputException("Filename must be at most " + MAX_CODE_POINTS + " characters.");
        }
        if (".".equals(trimmed) || "..".equals(trimmed)) {
            throw new InvalidInputException("Filename is invalid.");
        }
        for (int i = 0; i < trimmed.length(); ) {
            int cp = trimmed.codePointAt(i);
            if (cp == '/'
                    || cp == '\\'
                    || cp == '"'
                    || cp == 0
                    || Character.isISOControl(cp)
                    || isBidiControl(cp)) {
                throw new InvalidInputException("Filename contains disallowed characters.");
            }
            i += Character.charCount(cp);
        }

        int lastDot = trimmed.lastIndexOf('.');
        if (lastDot <= 0 || lastDot == trimmed.length() - 1) {
            throw new UnsupportedDocumentException("Only PDF, DOCX, and TXT files are supported.");
        }
        String extension = trimmed.substring(lastDot + 1).toLowerCase(Locale.ROOT);
        String mediaType = SUPPORTED_EXTENSIONS.get(extension);
        if (mediaType == null) {
            throw new UnsupportedDocumentException("Only PDF, DOCX, and TXT files are supported.");
        }
        return new ValidatedFilename(trimmed, extension, mediaType);
    }

    /** Rejects Unicode bidirectional formatting/override/isolate controls used for filename spoofing. */
    private static boolean isBidiControl(int cp) {
        return cp == 0x200E // LRM
                || cp == 0x200F // RLM
                || (cp >= 0x202A && cp <= 0x202E) // LRE, RLE, PDF, LRO, RLO
                || (cp >= 0x2066 && cp <= 0x2069); // LRI, RLI, FSI, PDI
    }
}
