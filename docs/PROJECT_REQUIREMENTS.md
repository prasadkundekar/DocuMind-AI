# Project requirements

DocuMind AI: "Your documents. Your knowledge. One intelligent workspace."
Users upload documents, organize them and ask questions answered only from their content, with citations.

## Functional requirements
| ID | Requirement | Phase |
|----|-------------|-------|
| F1 | Register, log in, refresh, log out; users see only their own data | 2 |
| F2 | Collections (create, rename, delete, assign documents) | 3 |
| F3 | Upload, list, download, delete PDF, DOCX, TXT (max 25 MB) | 3 |
| F4 | Processing status: UPLOADED, PROCESSING, READY, FAILED, with a reason and retry | 4 |
| F5 | Text extraction, cleaning, chunking with page or section metadata | 4 |
| F6 | 384-dimension all-MiniLM-L6-v2 embeddings stored in pgvector | 5 |
| F7 | Semantic and hybrid (vector + keyword) search, filterable by collection or document | 5 |
| F8 | RAG answers through a configurable OpenAI-compatible API, with citations and page references | 6 |
| F9 | Conversation history | 6 |
| F10 | Dashboard and document statistics | 7 |

## Non-functional requirements (targets to measure, not yet measured)
- Search p95 under 1 s with 10,000 chunks on a development laptop.
- A 100-page text PDF processed in under 2 minutes on CPU.
- No cross-user data access, proven by tests.
- Runs on Windows 11 with Docker Desktop (8 GB RAM for Docker recommended from Phase 5).

## Out of scope for v1
OCR of scanned PDFs (they fail with a clear reason), sharing between users, billing, mobile apps.
