export const MAX_FILE_BYTES = 26_214_400 // 25 MiB (matches backend StorageProperties.DEFAULT_MAX_FILE_BYTES)
export const MAX_FILENAME_CODE_POINTS = 255
export const MAX_SEARCH_CODE_POINTS = 255
export const MAX_COLLECTION_NAME_CODE_POINTS = 100
export const MAX_COLLECTION_DESCRIPTION_CODE_POINTS = 500

export type DocumentStatus = 'UPLOADED' | 'PROCESSING' | 'READY' | 'FAILED'
export type SupportedMediaType =
  | 'application/pdf'
  | 'application/vnd.openxmlformats-officedocument.wordprocessingml.document'
  | 'text/plain'
export type DocumentSort =
  | 'createdAt,desc'
  | 'createdAt,asc'
  | 'filename,asc'
  | 'filename,desc'
  | 'sizeBytes,desc'
  | 'sizeBytes,asc'
  | 'status,asc'
  | 'status,desc'

export const SUPPORTED_EXTENSIONS = new Set(['pdf', 'docx', 'txt'])
export const ALLOWED_DOCUMENT_STATUSES = new Set<DocumentStatus>(['UPLOADED', 'PROCESSING', 'READY', 'FAILED'])
export const ALLOWED_MEDIA_TYPES = new Set<SupportedMediaType>([
  'application/pdf',
  'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
  'text/plain',
])
export const ALLOWED_DOCUMENT_SORTS = new Set<DocumentSort>([
  'createdAt,desc',
  'createdAt,asc',
  'filename,asc',
  'filename,desc',
  'sizeBytes,desc',
  'sizeBytes,asc',
  'status,asc',
  'status,desc',
])
export const ALLOWED_PAGE_SIZES = new Set([10, 20, 50, 100])
export const DEFAULT_DOCUMENT_PAGE_SIZE = 20
export const MAX_DOCUMENT_PAGE_SIZE = 100

const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i

export type DocumentScope = 'all' | 'unassigned' | string

export interface ParsedDocumentSearchState {
  scope: DocumentScope
  q: string
  status?: DocumentStatus
  mediaType?: SupportedMediaType
  sort: DocumentSort
  page: number
  size: number
  warnings: string[]
}

/** Counts Unicode code points (matches Java codePointCount and PostgreSQL char_length). */
export function codePointLength(value: string): number {
  return [...value].length
}

export function isValidUuid(value: string | null | undefined): value is string {
  return typeof value === 'string' && UUID_PATTERN.test(value.trim())
}

function isBidiControl(codePoint: number): boolean {
  return (
    codePoint === 0x200e || // LRM
    codePoint === 0x200f || // RLM
    (codePoint >= 0x202a && codePoint <= 0x202e) || // LRE, RLE, PDF, LRO, RLO
    (codePoint >= 0x2066 && codePoint <= 0x2069) // LRI, RLI, FSI, PDI
  )
}

function isIsoControl(codePoint: number): boolean {
  return codePoint <= 0x1f || (codePoint >= 0x7f && codePoint <= 0x9f)
}

/** Mirrors backend DocumentFilenameValidator rules. Returns null when valid, or an error message. */
export function validateDocumentFilename(rawFilename: string): string | null {
  const trimmed = rawFilename.trim()
  if (trimmed.length === 0) {
    return 'Filename is required.'
  }
  if (codePointLength(trimmed) > MAX_FILENAME_CODE_POINTS) {
    return `Filename must be at most ${MAX_FILENAME_CODE_POINTS} characters.`
  }
  if (trimmed === '.' || trimmed === '..') {
    return 'Filename is invalid.'
  }
  for (const ch of trimmed) {
    const cp = ch.codePointAt(0)!
    if (ch === '/' || ch === '\\' || ch === '"' || cp === 0 || isIsoControl(cp) || isBidiControl(cp)) {
      return 'Filename contains disallowed characters.'
    }
  }
  const lastDot = trimmed.lastIndexOf('.')
  if (lastDot <= 0 || lastDot === trimmed.length - 1) {
    return 'Only PDF, DOCX, and TXT files are supported.'
  }
  const extension = trimmed.slice(lastDot + 1).toLowerCase()
  if (!SUPPORTED_EXTENSIONS.has(extension)) {
    return 'Only PDF, DOCX, and TXT files are supported.'
  }
  return null
}

export function validateUploadFile(file: File): string | null {
  const filenameError = validateDocumentFilename(file.name)
  if (filenameError) {
    return filenameError
  }
  if (file.size <= 0) {
    return 'File must not be empty.'
  }
  if (file.size > MAX_FILE_BYTES) {
    return 'File exceeds the maximum allowed size of 25 MiB.'
  }
  return null
}

export function validateCollectionName(rawName: string): string | null {
  const trimmed = rawName.trim()
  if (trimmed.length === 0) {
    return 'Collection name is required.'
  }
  if (codePointLength(trimmed) > MAX_COLLECTION_NAME_CODE_POINTS) {
    return `Collection name must be at most ${MAX_COLLECTION_NAME_CODE_POINTS} characters.`
  }
  return null
}

export function validateCollectionDescription(rawDescription: string): string | null {
  const trimmed = rawDescription.trim()
  if (trimmed.length === 0) {
    return null
  }
  if (codePointLength(trimmed) > MAX_COLLECTION_DESCRIPTION_CODE_POINTS) {
    return `Description must be at most ${MAX_COLLECTION_DESCRIPTION_CODE_POINTS} characters.`
  }
  return null
}

export function validateSearchQuery(rawQuery: string): string | null {
  const trimmed = rawQuery.trim()
  if (trimmed.length === 0) {
    return null
  }
  if (codePointLength(trimmed) > MAX_SEARCH_CODE_POINTS) {
    return `Search query must be at most ${MAX_SEARCH_CODE_POINTS} characters.`
  }
  return null
}

/**
 * Safely parses URL search parameters into validated document list state.
 * Never produces mutually exclusive collectionId and unassigned filters.
 */
export function parseDocumentListSearchParams(searchParams: URLSearchParams): ParsedDocumentSearchState {
  const warnings: string[] = []

  const rawScope = searchParams.get('scope')?.trim()
  let scope: DocumentScope = 'all'
  if (rawScope && rawScope !== 'all') {
    if (rawScope === 'unassigned') {
      scope = 'unassigned'
    } else if (isValidUuid(rawScope)) {
      scope = rawScope
    } else {
      warnings.push('Invalid collection filter ignored.')
    }
  }

  const rawQuery = searchParams.get('q')?.trim() ?? ''
  let q = ''
  if (rawQuery.length > 0) {
    const qError = validateSearchQuery(rawQuery)
    if (qError) {
      warnings.push(qError)
    } else {
      q = rawQuery
    }
  }

  const rawStatus = searchParams.get('status')?.trim().toUpperCase()
  let status: DocumentStatus | undefined
  if (rawStatus) {
    if (ALLOWED_DOCUMENT_STATUSES.has(rawStatus as DocumentStatus)) {
      status = rawStatus as DocumentStatus
    } else {
      warnings.push('Unsupported document status filter ignored.')
    }
  }

  const rawMediaType = searchParams.get('mediaType')?.trim().toLowerCase()
  let mediaType: SupportedMediaType | undefined
  if (rawMediaType) {
    if (ALLOWED_MEDIA_TYPES.has(rawMediaType as SupportedMediaType)) {
      mediaType = rawMediaType as SupportedMediaType
    } else {
      warnings.push('Unsupported file type filter ignored.')
    }
  }

  const rawSort = searchParams.get('sort')?.trim()
  let sort: DocumentSort = 'createdAt,desc'
  if (rawSort) {
    if (ALLOWED_DOCUMENT_SORTS.has(rawSort as DocumentSort)) {
      sort = rawSort as DocumentSort
    } else {
      warnings.push('Unsupported sort option reset to newest first.')
    }
  }

  const rawPage = searchParams.get('page')
  let page = 0
  if (rawPage !== null && rawPage.trim() !== '') {
    const parsedPage = Number(rawPage)
    if (/^\d+$/.test(rawPage.trim()) && Number.isSafeInteger(parsedPage) && parsedPage >= 0) {
      page = parsedPage
    } else {
      warnings.push('Invalid page number reset to page 1.')
    }
  }

  const rawSize = searchParams.get('size')
  let size = DEFAULT_DOCUMENT_PAGE_SIZE
  if (rawSize !== null && rawSize.trim() !== '') {
    const parsedSize = Number(rawSize)
    if (/^\d+$/.test(rawSize.trim()) && ALLOWED_PAGE_SIZES.has(parsedSize)) {
      size = parsedSize
    } else {
      warnings.push(`Invalid page size reset to ${DEFAULT_DOCUMENT_PAGE_SIZE}.`)
    }
  }

  return { scope, q, status, mediaType, sort, page, size, warnings }
}

