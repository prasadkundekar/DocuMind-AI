package com.documind.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DocumentContentValidatorTest {
    private static final String VALID_CONTENT_TYPES =
            """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
              <Override PartName="/word/document.xml"
                ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
            </Types>
            """;

    @TempDir Path tempDir;
    private LocalDocumentStorage storage;
    private DocumentContentValidator validator;

    @BeforeEach
    void setUp() {
        storage = new LocalDocumentStorage(tempDir);
        validator = new DocumentContentValidator();
    }

    @Test
    void acceptsValidPdfDocxAndUtf8TxtIncludingLeadingMz() throws IOException {
        byte[] pdf = "%PDF-1.7\n1 0 obj\n<<>>\nendobj\n".getBytes(StandardCharsets.US_ASCII);
        try (var staged = storage.stage(new ByteArrayInputStream(pdf), StorageProperties.DEFAULT_MAX_FILE_BYTES)) {
            var res = validator.validate(staged, "report.pdf");
            assertThat(res.mediaType()).isEqualTo(DocumentContentValidator.MEDIA_PDF);
            assertThat(res.canonicalExtension()).isEqualTo("pdf");
        }

        byte[] docx = buildZip(Map.of(
                "[Content_Types].xml", VALID_CONTENT_TYPES.getBytes(StandardCharsets.UTF_8),
                "word/document.xml", "<w:document/>".getBytes(StandardCharsets.UTF_8)));
        try (var staged = storage.stage(new ByteArrayInputStream(docx), StorageProperties.DEFAULT_MAX_FILE_BYTES)) {
            var res = validator.validate(staged, "contract.docx");
            assertThat(res.mediaType()).isEqualTo(DocumentContentValidator.MEDIA_DOCX);
            assertThat(res.canonicalExtension()).isEqualTo("docx");
        }

        // Valid multi-byte UTF-8 crossing an 8 KiB chunk boundary
        byte[] txt = ("a".repeat(8190) + "\uD83D\uDE80 hello world\n").getBytes(StandardCharsets.UTF_8);
        try (var staged = storage.stage(new ByteArrayInputStream(txt), StorageProperties.DEFAULT_MAX_FILE_BYTES)) {
            var res = validator.validate(staged, "notes.txt");
            assertThat(res.mediaType()).isEqualTo(DocumentContentValidator.MEDIA_TXT);
        }

        // Legitimate plain-text starting with "MZ" must NOT be falsely flagged as executable.
        byte[] mzTxt = "MZ Corp quarterly notes\nRevenue summary.".getBytes(StandardCharsets.UTF_8);
        try (var staged = storage.stage(new ByteArrayInputStream(mzTxt), StorageProperties.DEFAULT_MAX_FILE_BYTES)) {
            var res = validator.validate(staged, "mz-notes.txt");
            assertThat(res.mediaType()).isEqualTo(DocumentContentValidator.MEDIA_TXT);
        }
    }

    @Test
    void rejectsSpoofedExtensionsAndBinaryDisguisedAsText() throws IOException {
        byte[] pdf = "%PDF-1.7\ncontent".getBytes(StandardCharsets.US_ASCII);
        try (var staged = storage.stage(new ByteArrayInputStream(pdf), StorageProperties.DEFAULT_MAX_FILE_BYTES)) {
            assertThatThrownBy(() -> validator.validate(staged, "fake.txt"))
                    .isInstanceOf(UnsupportedDocumentException.class);
        }

        byte[] html = "<html><script>alert(1)</script></html>".getBytes(StandardCharsets.UTF_8);
        try (var staged = storage.stage(new ByteArrayInputStream(html), StorageProperties.DEFAULT_MAX_FILE_BYTES)) {
            assertThatThrownBy(() -> validator.validate(staged, "fake.pdf"))
                    .isInstanceOf(UnsupportedDocumentException.class);
        }

        byte[] plainZip = buildZip(Map.of("hello.txt", "world".getBytes(StandardCharsets.UTF_8)));
        try (var staged = storage.stage(new ByteArrayInputStream(plainZip), StorageProperties.DEFAULT_MAX_FILE_BYTES)) {
            assertThatThrownBy(() -> validator.validate(staged, "fake.docx"))
                    .isInstanceOf(UnsupportedDocumentException.class);
        }

        byte[] nulTxt = new byte[] {'h', 'e', 'l', 0, 'o'};
        try (var staged = storage.stage(new ByteArrayInputStream(nulTxt), StorageProperties.DEFAULT_MAX_FILE_BYTES)) {
            assertThatThrownBy(() -> validator.validate(staged, "binary.txt"))
                    .isInstanceOf(UnsupportedDocumentException.class);
        }

        byte[] invalidUtf8 = new byte[] {(byte) 0xFF, (byte) 0xFE, (byte) 0xFD};
        try (var staged = storage.stage(new ByteArrayInputStream(invalidUtf8), StorageProperties.DEFAULT_MAX_FILE_BYTES)) {
            assertThatThrownBy(() -> validator.validate(staged, "bad.txt"))
                    .isInstanceOf(UnsupportedDocumentException.class);
        }
    }

    @Test
    void rejectsDocxWithoutWordprocessingMlContentType() throws IOException {
        byte[] fakeDocx = buildZip(Map.of(
                "[Content_Types].xml", "<Types><Override ContentType=\"text/plain\"/></Types>".getBytes(StandardCharsets.UTF_8),
                "word/document.xml", "<w:document/>".getBytes(StandardCharsets.UTF_8)));
        try (var staged = storage.stage(new ByteArrayInputStream(fakeDocx), StorageProperties.DEFAULT_MAX_FILE_BYTES)) {
            assertThatThrownBy(() -> validator.validate(staged, "impostor.docx"))
                    .isInstanceOf(UnsupportedDocumentException.class);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "../escape.xml",
        "/etc/passwd",
        "word\\document.xml",
        "C:evil.xml",
        "./word/dot.xml",
        "word/./dot.xml",
        "word/bad\n.xml"
    })
    void rejectsDocxWithUnsafeArchiveEntryNames(String badEntryName) {
        StagedObject stub = stubDocx(List.of(
                new StagedObject.ArchiveEntryInfo("[Content_Types].xml", 100, 100, false),
                new StagedObject.ArchiveEntryInfo("word/document.xml", 100, 100, false),
                new StagedObject.ArchiveEntryInfo(badEntryName, 10, 10, false)),
                Map.of(
                        "[Content_Types].xml", () -> new ByteArrayInputStream(VALID_CONTENT_TYPES.getBytes(StandardCharsets.UTF_8)),
                        "word/document.xml", () -> new ByteArrayInputStream("<w:document/>".getBytes(StandardCharsets.UTF_8)),
                        badEntryName, () -> new ByteArrayInputStream("x".getBytes(StandardCharsets.UTF_8))));

        assertThatThrownBy(() -> validator.validate(stub, "bad.docx"))
                .isInstanceOf(UnsupportedDocumentException.class);
    }

    @Test
    void rejectsDocxWithDuplicateEntryNames() {
        StagedObject stub = stubDocx(List.of(
                new StagedObject.ArchiveEntryInfo("[Content_Types].xml", 100, 100, false),
                new StagedObject.ArchiveEntryInfo("word/document.xml", 100, 100, false),
                new StagedObject.ArchiveEntryInfo("word/document.xml", 100, 100, false)),
                Map.of(
                        "[Content_Types].xml", () -> new ByteArrayInputStream(VALID_CONTENT_TYPES.getBytes(StandardCharsets.UTF_8)),
                        "word/document.xml", () -> {
                            throw new AssertionError("Should reject duplicates before decompressing any entry");
                        }));

        assertThatThrownBy(() -> validator.validate(stub, "dup.docx"))
                .isInstanceOf(UnsupportedDocumentException.class)
                .hasMessageContaining("duplicate");
    }

    @ParameterizedTest
    @ValueSource(longs = {-1L, 0L})
    void rejectsDocxEntryAboveRatioThresholdWithUnknownOrZeroCompressedSize(long compressedSize) {
        long aboveThreshold = DocumentContentValidator.DOCX_RATIO_CHECK_THRESHOLD + 1;
        StagedObject stub = stubDocx(List.of(
                new StagedObject.ArchiveEntryInfo("[Content_Types].xml", 200, 200, false),
                new StagedObject.ArchiveEntryInfo("word/document.xml", compressedSize, aboveThreshold, false)),
                Map.of(
                        "[Content_Types].xml", () -> new ByteArrayInputStream(VALID_CONTENT_TYPES.getBytes(StandardCharsets.UTF_8)),
                        "word/document.xml", () -> new RepeatingInputStream(aboveThreshold)));

        assertThatThrownBy(() -> validator.validate(stub, "unknown-size.docx"))
                .isInstanceOf(UnsupportedDocumentException.class)
                .hasMessageContaining("compressed size");
    }

    @Test
    void enforcesPerEntryAndAggregateDecompressionBoundaries() {
        long maxEntry = DocumentContentValidator.DOCX_MAX_ENTRY_BYTES;

        // Exact 25 MiB entry with 1:1 compressed size -> accepted
        StagedObject exactEntry = stubDocx(List.of(
                new StagedObject.ArchiveEntryInfo("[Content_Types].xml", 200, 200, false),
                new StagedObject.ArchiveEntryInfo("word/document.xml", maxEntry, maxEntry, false)),
                Map.of(
                        "[Content_Types].xml", () -> new ByteArrayInputStream(VALID_CONTENT_TYPES.getBytes(StandardCharsets.UTF_8)),
                        "word/document.xml", () -> new RepeatingInputStream(maxEntry)));
        assertThat(validator.validate(exactEntry, "exact.docx").mediaType()).isEqualTo(DocumentContentValidator.MEDIA_DOCX);

        // 25 MiB + 1 byte -> rejected
        StagedObject overEntry = stubDocx(List.of(
                new StagedObject.ArchiveEntryInfo("[Content_Types].xml", 200, 200, false),
                new StagedObject.ArchiveEntryInfo("word/document.xml", maxEntry + 1, maxEntry + 1, false)),
                Map.of(
                        "[Content_Types].xml", () -> new ByteArrayInputStream(VALID_CONTENT_TYPES.getBytes(StandardCharsets.UTF_8)),
                        "word/document.xml", () -> new RepeatingInputStream(maxEntry + 1)));
        assertThatThrownBy(() -> validator.validate(overEntry, "over-entry.docx"))
                .isInstanceOf(UnsupportedDocumentException.class)
                .hasMessageContaining("entry exceeds maximum");

        // 5 entries * 25 MiB = 125 MiB total > 100 MiB aggregate -> rejected
        StagedObject overTotal = stubDocx(List.of(
                new StagedObject.ArchiveEntryInfo("[Content_Types].xml", 200, 200, false),
                new StagedObject.ArchiveEntryInfo("word/document.xml", maxEntry, maxEntry, false),
                new StagedObject.ArchiveEntryInfo("word/p1.xml", maxEntry, maxEntry, false),
                new StagedObject.ArchiveEntryInfo("word/p2.xml", maxEntry, maxEntry, false),
                new StagedObject.ArchiveEntryInfo("word/p3.xml", maxEntry, maxEntry, false),
                new StagedObject.ArchiveEntryInfo("word/p4.xml", maxEntry, maxEntry, false)),
                Map.of(
                        "[Content_Types].xml", () -> new ByteArrayInputStream(VALID_CONTENT_TYPES.getBytes(StandardCharsets.UTF_8)),
                        "word/document.xml", () -> new RepeatingInputStream(maxEntry),
                        "word/p1.xml", () -> new RepeatingInputStream(maxEntry),
                        "word/p2.xml", () -> new RepeatingInputStream(maxEntry),
                        "word/p3.xml", () -> new RepeatingInputStream(maxEntry),
                        "word/p4.xml", () -> new RepeatingInputStream(maxEntry)));
        assertThatThrownBy(() -> validator.validate(overTotal, "over-total.docx"))
                .isInstanceOf(UnsupportedDocumentException.class)
                .hasMessageContaining("archive exceeds maximum uncompressed size");
    }

    @Test
    void rejectsDocxExceedingCompressionRatioLimit() throws IOException {
        byte[] zeros = new byte[2 * 1024 * 1024];
        byte[] bomb = buildZip(Map.of(
                "[Content_Types].xml", VALID_CONTENT_TYPES.getBytes(StandardCharsets.UTF_8),
                "word/document.xml", zeros));
        try (var staged = storage.stage(new ByteArrayInputStream(bomb), StorageProperties.DEFAULT_MAX_FILE_BYTES)) {
            assertThatThrownBy(() -> validator.validate(staged, "bomb.docx"))
                    .isInstanceOf(UnsupportedDocumentException.class)
                    .hasMessageContaining("compression ratio");
        }
    }

    @Test
    void rejectsDocxWithSubstantiallyMoreThan500Entries() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("[Content_Types].xml"));
            zip.write(VALID_CONTENT_TYPES.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("word/document.xml"));
            zip.write("<w:document/>".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            for (int i = 0; i < 2000; i++) {
                zip.putNextEntry(new ZipEntry("word/extra-" + i + ".xml"));
                zip.write("x".getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }

        try (var staged = storage.stage(new ByteArrayInputStream(out.toByteArray()), StorageProperties.DEFAULT_MAX_FILE_BYTES)) {
            assertThatThrownBy(() -> validator.validate(staged, "many.docx"))
                    .isInstanceOf(UnsupportedDocumentException.class)
                    .hasMessageContaining("entry count");
        }
    }

    private static StagedObject stubDocx(
            List<StagedObject.ArchiveEntryInfo> entries,
            Map<String, java.util.function.Supplier<InputStream>> streams) {
        return new StagedObject() {
            @Override public String stagingId() { return "stub"; }
            @Override public long sizeBytes() { return 1024; }
            @Override public String sha256() { return "0".repeat(64); }
            @Override public boolean isPromoted() { return false; }
            @Override public InputStream openStream() { return new ByteArrayInputStream(new byte[] {0x50, 0x4B, 0x03, 0x04}); }
            @Override
            public void inspectArchive(int maxEntries, ArchiveInspector inspector) {
                if (entries.size() > maxEntries) {
                    throw new UnsupportedDocumentException("DOCX archive exceeds the maximum allowed entry count.");
                }
                inspector.inspect(new ArchiveView() {
                    @Override public List<ArchiveEntryInfo> entries() { return entries; }
                    @Override public InputStream openEntry(ArchiveEntryInfo entry) { return streams.get(entry.name()).get(); }
                });
            }
            @Override public void close() {}
        };
    }

    private static final class RepeatingInputStream extends InputStream {
        private long remaining;

        private RepeatingInputStream(long length) {
            this.remaining = length;
        }

        @Override
        public int read() {
            if (remaining <= 0) return -1;
            remaining--;
            return 'a';
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (remaining <= 0) return -1;
            int n = (int) Math.min(len, remaining);
            java.util.Arrays.fill(b, off, off + n, (byte) 'a');
            remaining -= n;
            return n;
        }
    }

    private static byte[] buildZip(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (var entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }
}
