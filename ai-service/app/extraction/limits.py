MAX_REQUEST_BYTES = 27_262_976  # 26 MiB complete multipart request limit
MAX_FILE_BYTES = 26_214_400  # 25 MiB raw uploaded file limit
STREAM_CHUNK_BYTES = 65_536  # 64 KiB streaming read chunk size

MAX_PDF_PAGES = 500
MAX_EXTRACTED_CHARS = 5_000_000
MAX_CHUNKS_PER_DOCUMENT = 5_000

DOCX_MAX_ENTRIES = 500
DOCX_MAX_ENTRY_BYTES = 26_214_400  # 25 MiB actual decompressed bytes per entry
DOCX_MAX_TOTAL_BYTES = 104_857_600  # 100 MiB actual decompressed bytes across archive
DOCX_CONTENT_TYPES_MAX_BYTES = 1_048_576  # 1 MiB cap for [Content_Types].xml
DOCX_RATIO_MIN_BYTES = 1_048_576  # apply ratio guard once actual entry bytes > 1 MiB
DOCX_MAX_COMPRESSION_RATIO = 100

MEDIA_PDF = "application/pdf"
MEDIA_DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
MEDIA_TXT = "text/plain"
SUPPORTED_MEDIA_TYPES = frozenset({MEDIA_PDF, MEDIA_DOCX, MEDIA_TXT})

DOCX_MAIN_CONTENT_TYPE = (
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"
)

