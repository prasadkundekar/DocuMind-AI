import axios, { type AxiosProgressEvent } from 'axios'
import { api, extractBlobErrorMessage, type MultipartRetryConfig, type PageResponse } from '@/lib/api'
import {
  ALLOWED_DOCUMENT_SORTS,
  ALLOWED_DOCUMENT_STATUSES,
  ALLOWED_MEDIA_TYPES,
  isValidUuid,
  MAX_DOCUMENT_PAGE_SIZE,
  validateSearchQuery,
  type DocumentSort,
  type DocumentStatus,
  type SupportedMediaType,
} from './documentValidation'

export const DOCUMENT_TRANSFER_TIMEOUT_MS = 120_000
export const DOWNLOAD_URL_REVOKE_MS = 60_000
const MAX_PENDING_OBJECT_URLS = 50

export interface DocumentResponse {
  id: string
  collectionId: string | null
  collectionName: string | null
  filename: string
  mediaType: SupportedMediaType
  sizeBytes: number
  sha256: string
  status: DocumentStatus
  failureReason: string | null
  pageCount: number | null
  createdAt: string
  updatedAt: string
}

export interface DocumentListParams {
  page?: number
  size?: number
  sort?: DocumentSort
  q?: string
  collectionId?: string
  unassigned?: boolean
  status?: DocumentStatus
  mediaType?: SupportedMediaType
}

export interface UploadDocumentOptions {
  file: File
  collectionId?: string | null
  signal?: AbortSignal
  onUploadProgress?: (event: AxiosProgressEvent) => void
}

export interface DownloadDocumentOptions {
  signal?: AbortSignal
}

export class DocumentDownloadError extends Error {
  readonly status?: number

  constructor(message: string, status?: number) {
    super(message)
    this.name = 'DocumentDownloadError'
    this.status = status
  }
}

export function buildDocumentQueryParams(params: DocumentListParams = {}): Record<string, string | number | boolean> {
  const page = params.page ?? 0
  const size = params.size ?? 20
  const sort = params.sort ?? 'createdAt,desc'

  if (!Number.isInteger(page) || page < 0) {
    throw new Error('Page index must be a non-negative integer.')
  }
  if (!Number.isInteger(size) || size < 1 || size > MAX_DOCUMENT_PAGE_SIZE) {
    throw new Error(`Page size must be between 1 and ${MAX_DOCUMENT_PAGE_SIZE}.`)
  }
  if (!ALLOWED_DOCUMENT_SORTS.has(sort)) {
    throw new Error('Unsupported document sort parameter.')
  }
  if (params.collectionId && params.unassigned) {
    throw new Error('Cannot combine collectionId and unassigned filters.')
  }

  const query: Record<string, string | number | boolean> = { page, size, sort }

  if (params.unassigned) {
    query.unassigned = true
  } else if (params.collectionId) {
    if (!isValidUuid(params.collectionId)) {
      throw new Error('Invalid collection ID filter.')
    }
    query.collectionId = params.collectionId
  }

  if (params.q !== undefined && params.q.trim().length > 0) {
    const qError = validateSearchQuery(params.q)
    if (qError) {
      throw new Error(qError)
    }
    query.q = params.q.trim()
  }

  if (params.status) {
    if (!ALLOWED_DOCUMENT_STATUSES.has(params.status)) {
      throw new Error('Unsupported document status filter.')
    }
    query.status = params.status
  }

  if (params.mediaType) {
    if (!ALLOWED_MEDIA_TYPES.has(params.mediaType)) {
      throw new Error('Unsupported media type filter.')
    }
    query.mediaType = params.mediaType
  }

  return query
}

export async function listDocuments(params: DocumentListParams = {}): Promise<PageResponse<DocumentResponse>> {
  const query = buildDocumentQueryParams(params)
  const { data } = await api.get<PageResponse<DocumentResponse>>('/documents', { params: query })
  return data
}

export async function getDocument(id: string): Promise<DocumentResponse> {
  if (!isValidUuid(id)) {
    throw new Error('Invalid document ID.')
  }
  const { data } = await api.get<DocumentResponse>(`/documents/${id}`)
  return data
}

/** Uploads a single file using a fresh FormData factory for safe 401 refresh retries. */
export async function uploadDocument(options: UploadDocumentOptions): Promise<DocumentResponse> {
  const collectionId = options.collectionId ?? null
  if (collectionId !== null && !isValidUuid(collectionId)) {
    throw new Error('Invalid target collection ID.')
  }

  const buildFormData = () => {
    const formData = new FormData()
    formData.append('file', options.file)
    if (collectionId !== null) {
      formData.append('collectionId', collectionId)
    }
    return formData
  }

  const config: MultipartRetryConfig = {
    timeout: DOCUMENT_TRANSFER_TIMEOUT_MS,
    signal: options.signal,
    onUploadProgress: options.onUploadProgress,
    buildFormData,
  }

  // Never set Content-Type manually so Axios/browser supplies the exact multipart boundary.
  const { data } = await api.post<DocumentResponse>('/documents', buildFormData(), config)
  return data
}

/** Presence-aware PATCH: sends only { collectionId: uuid | null }. Filenames are immutable. */
export async function assignDocumentCollection(id: string, collectionId: string | null): Promise<DocumentResponse> {
  if (!isValidUuid(id)) {
    throw new Error('Invalid document ID.')
  }
  if (collectionId !== null && !isValidUuid(collectionId)) {
    throw new Error('Invalid collection ID.')
  }
  const { data } = await api.patch<DocumentResponse>(`/documents/${id}`, { collectionId })
  return data
}

export async function deleteDocument(id: string): Promise<void> {
  if (!isValidUuid(id)) {
    throw new Error('Invalid document ID.')
  }
  await api.delete(`/documents/${id}`)
}

const pendingRevocations = new Map<string, number>()
let unloadListenerAttached = false

function handleBeforeUnload(): void {
  revokeAllPendingDownloadUrls()
}

function attachUnloadListener(): void {
  if (typeof window !== 'undefined' && !unloadListenerAttached) {
    window.addEventListener('beforeunload', handleBeforeUnload)
    unloadListenerAttached = true
  }
}

function detachUnloadListenerIfEmpty(): void {
  if (typeof window !== 'undefined' && unloadListenerAttached && pendingRevocations.size === 0) {
    window.removeEventListener('beforeunload', handleBeforeUnload)
    unloadListenerAttached = false
  }
}

function revokeTrackedUrl(url: string): void {
  const timerId = pendingRevocations.get(url)
  if (timerId !== undefined) {
    window.clearTimeout(timerId)
    pendingRevocations.delete(url)
  }
  URL.revokeObjectURL(url)
  detachUnloadListenerIfEmpty()
}

/** Immediately revokes all pending delayed download object URLs and clears their timers. */
export function revokeAllPendingDownloadUrls(): void {
  for (const [url, timerId] of pendingRevocations.entries()) {
    window.clearTimeout(timerId)
    URL.revokeObjectURL(url)
  }
  pendingRevocations.clear()
  detachUnloadListenerIfEmpty()
}

/** Triggers a safe anchor download with bounded, delayed object URL cleanup. */
export function triggerBlobDownload(blob: Blob, filename: string): string {
  // Enforce a hard ceiling on tracked URLs so bursts cannot leak memory unboundedly.
  while (pendingRevocations.size >= MAX_PENDING_OBJECT_URLS) {
    const oldestUrl = pendingRevocations.keys().next().value
    if (!oldestUrl) {
      break
    }
    revokeTrackedUrl(oldestUrl)
  }

  const objectUrl = URL.createObjectURL(blob)
  const anchor = document.createElement('a')
  anchor.href = objectUrl
  anchor.download = filename
  anchor.rel = 'noopener'
  document.body.appendChild(anchor)
  anchor.click()
  anchor.remove()

  attachUnloadListener()
  const timerId = window.setTimeout(() => {
    revokeTrackedUrl(objectUrl)
  }, DOWNLOAD_URL_REVOKE_MS)
  pendingRevocations.set(objectUrl, timerId)

  return objectUrl
}

export async function downloadDocument(
  id: string,
  filename: string,
  options: DownloadDocumentOptions = {},
): Promise<void> {
  if (!isValidUuid(id)) {
    throw new Error('Invalid document ID.')
  }

  try {
    const { data } = await api.get<Blob>(`/documents/${id}/content`, {
      responseType: 'blob',
      timeout: DOCUMENT_TRANSFER_TIMEOUT_MS,
      signal: options.signal,
    })
    triggerBlobDownload(data, filename)
  } catch (error) {
    const status = axios.isAxiosError(error) ? error.response?.status : undefined
    const message = await extractBlobErrorMessage(error, 'Failed to download document. Please try again.')
    throw new DocumentDownloadError(message, status)
  }
}

