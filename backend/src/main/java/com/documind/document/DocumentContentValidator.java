package com.documind.document;

import com.documind.common.InvalidInputException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Validates uploaded document content against actual bytes rather than trusting client MIME types.
 * Uses pure Java streaming inspection with strict archive decompression limits (no disk extraction).
 */
public class DocumentContentValidator {
    public static final String MEDIA_PDF = "application/pdf";
    public static final String MEDIA_DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    public static final String MEDIA_TXT = "text/plain";

    public static final int DOCX_MAX_ENTRIES = 500;
    public static final long DOCX_MAX_ENTRY_BYTES = 26_214_400L; // 25 MiB
    public static final long DOCX_MAX_TOTAL_BYTES = 104_857_600L; // 100 MiB
    public static final long DOCX_RATIO_CHECK_THRESHOLD = 1_048_576L; // 1 MiB
    public static final double DOCX_MAX_COMPRESSION_RATIO = 100.0;

    private static final String WORD_MAIN_CONTENT_TYPE =
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml";
    private static final String CONTENT_TYPES_ENTRY = "[Content_Types].xml";
    private static final String WORD_DOCUMENT_ENTRY = "word/document.xml";

    private static final Pattern PDF_HEADER = Pattern.compile("^%PDF-[12]\\.[0-9]");
    private static final Pattern DRIVE_PREFIX = Pattern.compile("^[A-Za-z]:");
    private static final int BUFFER_SIZE = 8192;

    public record ValidatedDocument(String filename, String canonicalExtension, String mediaType) {}

    public ValidatedDocument validate(StagedObject staged, String rawFilename) {
        DocumentFilenameValidator.ValidatedFilename fileInfo = DocumentFilenameValidator.validate(rawFilename);
        if (staged.sizeBytes() <= 0) {
            throw new InvalidInputException("File must not be empty.");
        }

        switch (fileInfo.extension()) {
            case "pdf" -> validatePdf(staged);
            case "docx" -> validateDocx(staged);
            case "txt" -> validateTxt(staged);
            default -> throw new UnsupportedDocumentException("Only PDF, DOCX, and TXT files are supported.");
        }

        return new ValidatedDocument(fileInfo.filename(), fileInfo.extension(), fileInfo.expectedMediaType());
    }

    private void validatePdf(StagedObject staged) {
        byte[] header = readHeader(staged, 16);
        String prefix = new String(header, StandardCharsets.US_ASCII);
        if (!PDF_HEADER.matcher(prefix).find()) {
            throw new UnsupportedDocumentException("File content is not a valid PDF document.");
        }
    }

    private void validateDocx(StagedObject staged) {
        byte[] header = readHeader(staged, 4);
        if (header.length < 4
                || header[0] != 0x50
                || header[1] != 0x4B
                || header[2] != 0x03
                || header[3] != 0x04) {
            throw new UnsupportedDocumentException("File content is not a valid DOCX archive.");
        }

        staged.inspectArchive(DOCX_MAX_ENTRIES, archive -> {
            if (archive.entries().size() > DOCX_MAX_ENTRIES) {
                throw new UnsupportedDocumentException("DOCX archive exceeds the maximum allowed entry count.");
            }

            // First pass: validate all entry names and reject duplicates before decompressing any entry.
            Set<String> seenNames = new HashSet<>(archive.entries().size());
            boolean hasContentTypes = false;
            boolean hasWordDocument = false;
            for (StagedObject.ArchiveEntryInfo entry : archive.entries()) {
                String name = entry.name();
                validateArchiveEntryName(name);
                if (!seenNames.add(name)) {
                    throw new UnsupportedDocumentException("DOCX archive contains duplicate entries.");
                }
                if (!entry.directory()) {
                    if (CONTENT_TYPES_ENTRY.equals(name)) {
                        hasContentTypes = true;
                    }
                    if (WORD_DOCUMENT_ENTRY.equals(name)) {
                        hasWordDocument = true;
                    }
                }
            }

            if (!hasContentTypes || !hasWordDocument) {
                throw new UnsupportedDocumentException("ZIP archive is not a valid WordprocessingML DOCX document.");
            }

            // Second pass: bounded streaming decompression with zero disk extraction.
            boolean hasWordMainContentType = false;
            long totalUncompressed = 0L;
            byte[] buffer = new byte[BUFFER_SIZE];

            for (StagedObject.ArchiveEntryInfo entry : archive.entries()) {
                if (entry.directory()) {
                    continue;
                }

                boolean isContentTypes = CONTENT_TYPES_ENTRY.equals(entry.name());
                long entryBytes = 0L;
                ByteArrayOutputStream contentTypesBytes = isContentTypes ? new ByteArrayOutputStream() : null;
                try (InputStream in = archive.openEntry(entry)) {
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        entryBytes += read;
                        totalUncompressed += read;

                        if (entryBytes > DOCX_MAX_ENTRY_BYTES) {
                            throw new UnsupportedDocumentException("DOCX entry exceeds maximum uncompressed size.");
                        }
                        if (totalUncompressed > DOCX_MAX_TOTAL_BYTES) {
                            throw new UnsupportedDocumentException("DOCX archive exceeds maximum uncompressed size.");
                        }
                        if (entryBytes > DOCX_RATIO_CHECK_THRESHOLD) {
                            if (entry.compressedSize() <= 0) {
                                throw new UnsupportedDocumentException(
                                        "DOCX entry exceeds ratio threshold with invalid or unknown compressed size.");
                            }
                            double ratio = (double) entryBytes / entry.compressedSize();
                            if (ratio > DOCX_MAX_COMPRESSION_RATIO) {
                                throw new UnsupportedDocumentException("DOCX archive exceeds maximum compression ratio.");
                            }
                        }
                        if (contentTypesBytes != null && contentTypesBytes.size() < 1_048_576) {
                            int remaining = 1_048_576 - contentTypesBytes.size();
                            contentTypesBytes.write(buffer, 0, Math.min(read, remaining));
                        }
                    }
                } catch (IOException ex) {
                    throw new UnsupportedDocumentException("DOCX archive entry is unreadable or corrupted.");
                }

                if (contentTypesBytes != null
                        && contentTypesBytes.toString(StandardCharsets.UTF_8).contains(WORD_MAIN_CONTENT_TYPE)) {
                    hasWordMainContentType = true;
                }
            }

            if (!hasWordMainContentType) {
                throw new UnsupportedDocumentException("ZIP archive is not a valid WordprocessingML DOCX document.");
            }
        });
    }

    private void validateTxt(StagedObject staged) {
        byte[] header = readHeader(staged, 8);
        if (matchesBinaryMagic(header)) {
            throw new UnsupportedDocumentException("File content appears to be binary, not plain text.");
        }

        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);

        ByteBuffer inBuf = ByteBuffer.allocate(BUFFER_SIZE);
        CharBuffer outBuf = CharBuffer.allocate(BUFFER_SIZE);
        byte[] chunk = new byte[BUFFER_SIZE];

        try (InputStream in = staged.openStream()) {
            boolean eof = false;
            while (!eof) {
                int space = inBuf.remaining();
                int read = space > 0 ? in.read(chunk, 0, space) : 0;
                if (read == -1) {
                    eof = true;
                } else if (read > 0) {
                    for (int i = 0; i < read; i++) {
                        if (chunk[i] == 0) {
                            throw new UnsupportedDocumentException("Plain text file must not contain NUL bytes.");
                        }
                    }
                    inBuf.put(chunk, 0, read);
                }

                inBuf.flip();
                outBuf.clear();
                CoderResult result = decoder.decode(inBuf, outBuf, eof);
                if (result.isError()) {
                    throw new UnsupportedDocumentException("Plain text file must be valid UTF-8.");
                }
                inBuf.compact();
            }

            outBuf.clear();
            if (decoder.flush(outBuf).isError()) {
                throw new UnsupportedDocumentException("Plain text file must be valid UTF-8.");
            }
        } catch (IOException ex) {
            throw new StorageException("Failed to inspect uploaded text file.", ex);
        }
    }

    private static void validateArchiveEntryName(String name) {
        if (name == null || name.isBlank()) {
            throw new UnsupportedDocumentException("DOCX archive contains an invalid entry name.");
        }
        if (name.startsWith("/") || name.startsWith("\\") || name.contains("\\")) {
            throw new UnsupportedDocumentException("DOCX archive contains a disallowed entry path.");
        }
        if (DRIVE_PREFIX.matcher(name).find()) {
            throw new UnsupportedDocumentException("DOCX archive contains a disallowed drive-prefixed path.");
        }
        for (int i = 0; i < name.length(); ) {
            int cp = name.codePointAt(i);
            if (cp == 0 || Character.isISOControl(cp)) {
                throw new UnsupportedDocumentException("DOCX archive entry name contains control characters.");
            }
            i += Character.charCount(cp);
        }
        for (String segment : name.split("/")) {
            if (".".equals(segment) || "..".equals(segment)) {
                throw new UnsupportedDocumentException("DOCX archive contains a path traversal or dot entry.");
            }
        }
    }

    /**
     * Checks unambiguous binary file signatures. Bare 2-byte {@code MZ} is intentionally excluded
     * so legitimate plain-text files starting with "MZ" are accepted; real PE executables are still
     * rejected by the full-stream NUL byte and strict UTF-8 checks.
     */
    private static boolean matchesBinaryMagic(byte[] h) {
        if (h.length >= 4 && h[0] == '%' && h[1] == 'P' && h[2] == 'D' && h[3] == 'F') {
            return true;
        }
        if (h.length >= 4 && h[0] == 0x50 && h[1] == 0x4B && h[2] == 0x03 && h[3] == 0x04) {
            return true;
        }
        if (h.length >= 4 && h[0] == 0x7F && h[1] == 'E' && h[2] == 'L' && h[3] == 'F') {
            return true;
        }
        if (h.length >= 8
                && (h[0] & 0xFF) == 0x89
                && h[1] == 'P'
                && h[2] == 'N'
                && h[3] == 'G') {
            return true;
        }
        if (h.length >= 3 && (h[0] & 0xFF) == 0xFF && (h[1] & 0xFF) == 0xD8 && (h[2] & 0xFF) == 0xFF) {
            return true;
        }
        return h.length >= 4 && h[0] == 'G' && h[1] == 'I' && h[2] == 'F' && h[3] == '8';
    }

    private static byte[] readHeader(StagedObject staged, int length) {
        try (InputStream in = staged.openStream()) {
            return in.readNBytes(length);
        } catch (IOException ex) {
            throw new StorageException("Failed to read uploaded file header.", ex);
        }
    }
}
