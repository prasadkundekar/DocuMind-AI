package com.documind.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.documind.common.InvalidInputException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DocumentFilenameValidatorTest {
    @Test
    void acceptsValidPdfDocxAndTxtFilenames() {
        var pdf = DocumentFilenameValidator.validate("  Annual Report 2026.PDF ");
        assertThat(pdf.filename()).isEqualTo("Annual Report 2026.PDF");
        assertThat(pdf.extension()).isEqualTo("pdf");
        assertThat(pdf.expectedMediaType()).isEqualTo("application/pdf");

        var docx = DocumentFilenameValidator.validate("contract-v2.docx");
        assertThat(docx.extension()).isEqualTo("docx");

        var txt = DocumentFilenameValidator.validate("notes.txt");
        assertThat(txt.extension()).isEqualTo("txt");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "\u65E5\u672C\u8A9E\u30EC\u30DD\u30FC\u30C8.pdf",
        "r\u00E9sum\u00E9-caf\u00E9.docx",
        "\uD83D\uDCC4notes.txt",
        "rapport-\u00E9t\u00E9-2026.pdf"
    })
    void acceptsOrdinaryInternationalUnicodeAndEmojiFilenames(String filename) {
        assertThat(DocumentFilenameValidator.validate(filename).filename()).isEqualTo(filename);
    }

    @Test
    void enforces255UnicodeCodePointsNotUtf16Length() {
        // 251 emojis (502 UTF-16 code units, 251 Unicode code points) + ".txt" (4 code points) = 255 code points.
        String valid = "\uD83D\uDCC4".repeat(251) + ".txt";
        assertThat(valid.length()).isGreaterThan(255);
        assertThat(valid.codePointCount(0, valid.length())).isEqualTo(255);
        assertThat(DocumentFilenameValidator.validate(valid).filename()).isEqualTo(valid);

        // 252 emojis + ".txt" = 256 Unicode code points -> MUST be rejected (never truncated).
        String tooLong = "\uD83D\uDCC4".repeat(252) + ".txt";
        assertThat(tooLong.codePointCount(0, tooLong.length())).isEqualTo(256);
        assertThatThrownBy(() -> DocumentFilenameValidator.validate(tooLong))
                .isInstanceOf(InvalidInputException.class)
                .hasMessageContaining("255");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "",
        "   ",
        ".",
        "..",
        "dir/file.pdf",
        "dir\\file.pdf",
        "file\u0000name.pdf",
        "file\rname.pdf",
        "file\nname.pdf",
        "file\tname.pdf",
        "file\"name.pdf",
        "a/b/c.txt",
        "report\u200E.pdf",
        "report\u200F.pdf",
        "report\u202A.pdf",
        "report\u202B.pdf",
        "report\u202C.pdf",
        "report\u202D.pdf",
        "report\u202Efdp.txt",
        "report\u2066.pdf",
        "report\u2067.pdf",
        "report\u2068.pdf",
        "report\u2069.pdf"
    })
    void rejectsDisallowedBidiOrInvalidFilenames(String filename) {
        assertThatThrownBy(() -> DocumentFilenameValidator.validate(filename))
                .isInstanceOf(InvalidInputException.class);
    }

    @Test
    void rejectsNullFilename() {
        assertThatThrownBy(() -> DocumentFilenameValidator.validate(null))
                .isInstanceOf(InvalidInputException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"readme", "archive.zip", "page.html", "script.exe", "sheet.xlsx", ".pdf", "file."})
    void rejectsUnsupportedOrMissingExtensions(String filename) {
        assertThatThrownBy(() -> DocumentFilenameValidator.validate(filename))
                .isInstanceOf(UnsupportedDocumentException.class);
    }
}
