import { api, type PageResponse } from '@/lib/api'
import { isValidUuid, validateCollectionDescription, validateCollectionName } from '@/features/documents/documentValidation'

export type CollectionSort =
  | 'name,asc'
  | 'name,desc'
  | 'createdAt,asc'
  | 'createdAt,desc'
  | 'updatedAt,asc'
  | 'updatedAt,desc'

export interface CollectionResponse {
  id: string
  name: string
  description: string | null
  documentCount: number
  createdAt: string
  updatedAt: string
}

export interface CreateCollectionPayload {
  name: string
  description?: string | null
}

export interface UpdateCollectionPayload {
  name?: string
  /** Omitted or null preserves the existing description; empty string "" clears it to null. */
  description?: string
}

export interface CollectionListParams {
  page?: number
  size?: number
  sort?: CollectionSort
}

export const DEFAULT_COLLECTION_PAGE_SIZE = 100
export const MAX_COLLECTION_PAGE_SIZE = 100

const ALLOWED_COLLECTION_SORTS = new Set<CollectionSort>([
  'name,asc',
  'name,desc',
  'createdAt,asc',
  'createdAt,desc',
  'updatedAt,asc',
  'updatedAt,desc',
])

export function buildCollectionListParams(params: CollectionListParams = {}): Required<CollectionListParams> {
  const page = params.page ?? 0
  const size = params.size ?? DEFAULT_COLLECTION_PAGE_SIZE
  const sort = params.sort ?? 'name,asc'

  if (!Number.isInteger(page) || page < 0) {
    throw new Error('Page index must be a non-negative integer.')
  }
  if (!Number.isInteger(size) || size < 1 || size > MAX_COLLECTION_PAGE_SIZE) {
    throw new Error(`Page size must be between 1 and ${MAX_COLLECTION_PAGE_SIZE}.`)
  }
  if (!ALLOWED_COLLECTION_SORTS.has(sort)) {
    throw new Error('Unsupported collection sort parameter.')
  }

  return { page, size, sort }
}

export async function listCollections(params: CollectionListParams = {}): Promise<PageResponse<CollectionResponse>> {
  const validated = buildCollectionListParams(params)
  const { data } = await api.get<PageResponse<CollectionResponse>>('/collections', { params: validated })
  return data
}

export async function getCollection(id: string): Promise<CollectionResponse> {
  if (!isValidUuid(id)) {
    throw new Error('Invalid collection ID.')
  }
  const { data } = await api.get<CollectionResponse>(`/collections/${id}`)
  return data
}

export async function createCollection(payload: CreateCollectionPayload): Promise<CollectionResponse> {
  const nameError = validateCollectionName(payload.name)
  if (nameError) {
    throw new Error(nameError)
  }
  const trimmedName = payload.name.trim()
  const body: CreateCollectionPayload = { name: trimmedName }

  if (payload.description !== undefined && payload.description !== null) {
    const descError = validateCollectionDescription(payload.description)
    if (descError) {
      throw new Error(descError)
    }
    const trimmedDesc = payload.description.trim()
    if (trimmedDesc.length > 0) {
      body.description = trimmedDesc
    }
  }

  const { data } = await api.post<CollectionResponse>('/collections', body)
  return data
}

export async function updateCollection(id: string, payload: UpdateCollectionPayload): Promise<CollectionResponse> {
  if (!isValidUuid(id)) {
    throw new Error('Invalid collection ID.')
  }

  const body: UpdateCollectionPayload = {}

  if (payload.name !== undefined) {
    const nameError = validateCollectionName(payload.name)
    if (nameError) {
      throw new Error(nameError)
    }
    body.name = payload.name.trim()
  }

  if (payload.description !== undefined) {
    const descError = validateCollectionDescription(payload.description)
    if (descError) {
      throw new Error(descError)
    }
    // Preserve empty string "" literally so the backend clears description to null.
    body.description = payload.description.trim()
  }

  const { data } = await api.patch<CollectionResponse>(`/collections/${id}`, body)
  return data
}

export async function deleteCollection(id: string): Promise<void> {
  if (!isValidUuid(id)) {
    throw new Error('Invalid collection ID.')
  }
  await api.delete(`/collections/${id}`)
}

