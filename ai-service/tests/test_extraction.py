import struct
import zipfile
from pathlib import Path

import pytest

from app.errors import ProcessingError
from app.extraction.docx import DocxExtractor
from app.extraction.limits import DOCX_MAX_ENTRIES, MEDIA_DOCX, MEDIA_PDF, MEDIA_TXT
from app.extraction.normalize import normalize_text
from app.extraction.pdf import PdfExtractor
from app.extraction.txt import TxtExtractor
from app.extraction.validation import validate_docx_archive, validate_pdf_signature
from tests.fixtures import build_docx_bytes, build_pdf_bytes, build_zip_bytes


def test_normalize_text_handles_unicode_controls_dehyphenation_and_whitespace():
    raw = "e\u0301clair\r\n\r\n\r\nmulti-\nword\x07   line\t\there\r"
    assert normalize_text(raw, dehyphenate_pdf=True) == "éclair\n\nmultiword line here"


def test_pdf_extractor_preserves_page_numbers_and_rejects_bad_pdfs(tmp_path: Path):
    pdf_path = tmp_path / "sample.pdf"
    pdf_path.write_bytes(build_pdf_bytes(["First page text.", "", "Third page text."]))
    doc = PdfExtractor().extract(pdf_path)
    assert doc.page_count == 3
    assert [(s.page_number, s.text) for s in doc.segments] == [
        (1, "First page text."),
        (3, "Third page text."),
    ]

    # Encrypted PDF
    enc_path = tmp_path / "enc.pdf"
    enc_path.write_bytes(build_pdf_bytes(["Secret"], encrypt_password="pw"))
    with pytest.raises(ProcessingError) as exc:
        PdfExtractor().extract(enc_path)
    assert exc.value.code == "ENCRYPTED_DOCUMENT"

    # Blank / image-only PDF
    blank_path = tmp_path / "blank.pdf"
    blank_path.write_bytes(build_pdf_bytes(["", ""]))
    with pytest.raises(ProcessingError) as exc:
        PdfExtractor().extract(blank_path)
    assert exc.value.code == "EMPTY_EXTRACTED_TEXT"

    # > 500 pages
    big_path = tmp_path / "big.pdf"
    big_path.write_bytes(build_pdf_bytes(["p"] * 501))
    with pytest.raises(ProcessingError) as exc:
        PdfExtractor().extract(big_path)
    assert exc.value.code == "EXTRACTION_LIMIT_EXCEEDED"

    # Spoofed PDF signature
    fake_pdf = tmp_path / "fake.pdf"
    fake_pdf.write_bytes(b"NOT A PDF AT ALL")
    with pytest.raises(ProcessingError) as exc:
        validate_pdf_signature(fake_pdf)
    assert exc.value.status_code == 415

    # Corrupt PDF body with valid signature
    corrupt_pdf = tmp_path / "corrupt.pdf"
    corrupt_pdf.write_bytes(b"%PDF-1.7\ngarbage bytes")
    with pytest.raises(ProcessingError) as exc:
        PdfExtractor().extract(corrupt_pdf)
    assert exc.value.code == "CORRUPT_DOCUMENT"


def test_docx_extractor_reads_headings_paragraphs_and_tables(tmp_path: Path):
    docx_path = tmp_path / "spec.docx"
    docx_path.write_bytes(
        build_docx_bytes(
            headings_and_paragraphs=[
                ("Heading 1", "Overview"),
                (None, "Intro paragraph."),
                ("Heading 2", "Details"),
                (None, "More context."),
            ],
            table_rows=[["Key", "Value"], ["Mode", "Private"]],
        )
    )
    doc = DocxExtractor().extract(docx_path)
    assert doc.page_count is None
    assert doc.segments[0].section == "Overview"
    assert doc.segments[1].text == "Intro paragraph."
    assert doc.segments[1].section == "Overview"
    assert doc.segments[2].section == "Details"
    assert "Key | Value" in doc.segments[-1].text
    assert doc.segments[-1].page_number is None


def test_docx_validation_rejects_actual_per_entry_limit_with_extraction_limit_exceeded(tmp_path: Path, monkeypatch):
    from app.extraction import validation

    # [Content_Types].xml > 1 MiB actual bytes -> 422 EXTRACTION_LIMIT_EXCEEDED
    big_ct = tmp_path / "big_ct.docx"
    big_ct.write_bytes(
        build_zip_bytes(
            [
                ("[Content_Types].xml", b"A" * (1_048_576 + 1024)),
                ("_rels/.rels", b"<Relationships/>"),
                ("word/document.xml", b"<document/>"),
            ]
        )
    )
    with pytest.raises(ProcessingError) as exc:
        validate_docx_archive(big_ct)
    assert exc.value.status_code == 422
    assert exc.value.code == "EXTRACTION_LIMIT_EXCEEDED"

    # Regular entry > DOCX_MAX_ENTRY_BYTES actual decompressed bytes -> 422 EXTRACTION_LIMIT_EXCEEDED
    monkeypatch.setattr(validation, "DOCX_MAX_ENTRY_BYTES", 100_000)
    monkeypatch.setattr(validation, "DOCX_MAX_TOTAL_BYTES", 500_000)
    big_entry = tmp_path / "big_entry.docx"
    big_entry.write_bytes(
        build_zip_bytes(
            [
                ("[Content_Types].xml", b"<Types/>"),
                ("_rels/.rels", b"<Relationships/>"),
                ("word/document.xml", b"<document/>"),
                ("word/data.bin", b"B" * 100_001),
            ]
        )
    )
    with pytest.raises(ProcessingError) as exc:
        validate_docx_archive(big_entry)
    assert exc.value.status_code == 422
    assert exc.value.code == "EXTRACTION_LIMIT_EXCEEDED"


def test_docx_validation_rejects_actual_aggregate_limit_with_extraction_limit_exceeded(tmp_path: Path, monkeypatch):
    from app.extraction import validation

    # Each entry is strictly under per-entry limit (100_000), but aggregate exceeds 200_000.
    monkeypatch.setattr(validation, "DOCX_MAX_ENTRY_BYTES", 100_000)
    monkeypatch.setattr(validation, "DOCX_MAX_TOTAL_BYTES", 200_000)
    agg_over = tmp_path / "agg_over.docx"
    agg_over.write_bytes(
        build_zip_bytes(
            [
                ("[Content_Types].xml", b"<Types/>"),
                ("_rels/.rels", b"<Relationships/>"),
                ("word/document.xml", b"<document/>"),
                ("word/part1.bin", b"1" * 80_000),
                ("word/part2.bin", b"2" * 80_000),
                ("word/part3.bin", b"3" * 80_000),
            ]
        )
    )
    with pytest.raises(ProcessingError) as exc:
        validate_docx_archive(agg_over)
    assert exc.value.status_code == 422
    assert exc.value.code == "EXTRACTION_LIMIT_EXCEEDED"


def test_docx_validation_rejects_corrupt_and_tampered_zips_with_corrupt_document(tmp_path: Path):
    # Plain ZIP missing WordprocessingML entries -> 415 UNSUPPORTED_MEDIA_TYPE
    plain_zip = tmp_path / "plain.docx"
    plain_zip.write_bytes(build_zip_bytes([("hello.txt", b"hello")]))
    with pytest.raises(ProcessingError) as exc:
        validate_docx_archive(plain_zip)
    assert exc.value.status_code == 415

    # Path traversal entry -> 422 CORRUPT_DOCUMENT
    traversal = tmp_path / "trav.docx"
    traversal.write_bytes(build_zip_bytes([("../evil.xml", b"x")]))
    with pytest.raises(ProcessingError) as exc:
        validate_docx_archive(traversal)
    assert exc.value.status_code == 422
    assert exc.value.code == "CORRUPT_DOCUMENT"

    # Too many entries (> 500) -> 422 EXTRACTION_LIMIT_EXCEEDED
    many = tmp_path / "many.docx"
    many.write_bytes(build_zip_bytes([(f"word/f{i}.xml", b"a") for i in range(DOCX_MAX_ENTRIES + 1)]))
    with pytest.raises(ProcessingError) as exc:
        validate_docx_archive(many)
    assert exc.value.status_code == 422
    assert exc.value.code == "EXTRACTION_LIMIT_EXCEEDED"

    # DTD / ENTITY declaration inside [Content_Types].xml -> 422 CORRUPT_DOCUMENT
    dtd_docx = tmp_path / "dtd.docx"
    dtd_docx.write_bytes(
        build_zip_bytes(
            [
                ("[Content_Types].xml", b"<!DOCTYPE foo [<!ENTITY x 'bomb'>]><Types/>"),
                ("_rels/.rels", b"<Relationships/>"),
                ("word/document.xml", b"<document/>"),
            ]
        )
    )
    with pytest.raises(ProcessingError) as exc:
        validate_docx_archive(dtd_docx)
    assert exc.value.status_code == 422
    assert exc.value.code == "CORRUPT_DOCUMENT"

    # Binary-tampered ZIP header (claims file_size=10 while stream is >1 MiB) -> 422 CORRUPT_DOCUMENT
    # (Python's zipfile aborts on CRC-32 mismatch before reading past the claimed size.)
    raw = bytearray(
        build_zip_bytes(
            [
                ("[Content_Types].xml", b"A" * (1_048_576 + 1024)),
                ("_rels/.rels", b"<Relationships/>"),
                ("word/document.xml", b"<document/>"),
            ]
        )
    )
    raw[22:26] = struct.pack("<I", 10)
    cd_offset = raw.find(b"PK\x01\x02")
    assert cd_offset != -1
    raw[cd_offset + 24 : cd_offset + 28] = struct.pack("<I", 10)
    spoofed = tmp_path / "spoofed.docx"
    spoofed.write_bytes(bytes(raw))
    with pytest.raises(ProcessingError) as exc:
        validate_docx_archive(spoofed)
    assert exc.value.status_code == 422
    assert exc.value.code == "CORRUPT_DOCUMENT"

    # Truncated/corrupt ZIP -> 422 CORRUPT_DOCUMENT
    corrupt = tmp_path / "bad.docx"
    corrupt.write_bytes(b"PK\x03\x04corrupted")
    with pytest.raises(ProcessingError) as exc:
        validate_docx_archive(corrupt)
    assert exc.value.status_code == 422
    assert exc.value.code == "CORRUPT_DOCUMENT"


def test_docx_validation_blocks_high_compression_ratio(tmp_path: Path):
    # 2 MiB of zeros compresses > 100:1 while remaining well under 25 MiB per entry.
    bomb = tmp_path / "ratio.docx"
    bomb.write_bytes(
        build_zip_bytes(
            [
                (
                    "[Content_Types].xml",
                    b'<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
                    b'<Override PartName="/word/document.xml" '
                    b'ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>'
                    b"</Types>",
                ),
                ("_rels/.rels", b"<Relationships/>"),
                ("word/document.xml", b"<document/>"),
                ("word/padding.bin", b"\x00" * (2 * 1024 * 1024)),
            ]
        )
    )
    with pytest.raises(ProcessingError) as exc:
        validate_docx_archive(bomb)
    assert exc.value.code == "EXTRACTION_LIMIT_EXCEEDED"


def test_txt_extractor_supports_unicode_mz_prefix_and_rejects_binary_or_bad_utf8(tmp_path: Path):
    good = tmp_path / "notes.txt"
    good.write_bytes("MZ Corp — café résumé 日本語\r\nLine two.".encode("utf-8"))
    doc = TxtExtractor().extract(good)
    assert doc.page_count is None
    assert doc.segments[0].text == "MZ Corp — café résumé 日本語\nLine two."

    bad_utf8 = tmp_path / "bad.txt"
    bad_utf8.write_bytes(b"\xff\xfe\xfd")
    with pytest.raises(ProcessingError) as exc:
        TxtExtractor().extract(bad_utf8)
    assert exc.value.code == "INVALID_ENCODING"

    nul_txt = tmp_path / "nul.txt"
    nul_txt.write_bytes(b"hello\x00world")
    with pytest.raises(ProcessingError) as exc:
        TxtExtractor().extract(nul_txt)
    assert exc.value.status_code == 415

    empty_txt = tmp_path / "empty.txt"
    empty_txt.write_text("   \r\n\t  ", encoding="utf-8")
    with pytest.raises(ProcessingError) as exc:
        TxtExtractor().extract(empty_txt)
    assert exc.value.code == "EMPTY_EXTRACTED_TEXT"

    # Char limit enforcement
    over_limit = tmp_path / "over.txt"
    over_limit.write_text("a" * 50, encoding="utf-8")
    with pytest.raises(ProcessingError) as exc:
        TxtExtractor(max_chars=20).extract(over_limit)
    assert exc.value.code == "EXTRACTION_LIMIT_EXCEEDED"


def test_registry_sanity_constants():
    assert MEDIA_PDF != MEDIA_DOCX != MEDIA_TXT
    assert zipfile.ZIP_DEFLATED == 8
