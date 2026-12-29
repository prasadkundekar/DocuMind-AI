import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, cleanup, renderHook, waitFor } from '@testing-library/react'
import type { ReactNode } from 'react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { api } from '@/lib/api'
import {
  buildCollectionListParams,
  createCollection,
  deleteCollection,
  updateCollection,
} from './collectionsApi'
import {
  collectionKeys,
  useCreateCollection,
  useDeleteCollection,
  useInfiniteCollections,
  useUpdateCollection,
} from './useCollections'
import { documentKeys } from '@/features/documents/useDocuments'

const COL_ID = '11111111-1111-4111-8111-111111111111'

afterEach(() => {
  cleanup()
  vi.restoreAllMocks()
})

function createWrapper(client: QueryClient) {
  return ({ children }: { children: ReactNode }) => (
    <QueryClientProvider client={client}>{children}</QueryClientProvider>
  )
}

describe('collectionsApi', () => {
  it('validates collection list params and enforces backend limits', () => {
    expect(buildCollectionListParams()).toEqual({ page: 0, size: 100, sort: 'name,asc' })
    expect(() => buildCollectionListParams({ page: -1 })).toThrow()
    expect(() => buildCollectionListParams({ size: 101 })).toThrow()
    expect(() => buildCollectionListParams({ sort: 'ownerId,asc' as never })).toThrow()
  })

  it('trims payloads on create and sends empty string "" to clear description on update', async () => {
    const postSpy = vi.spyOn(api, 'post').mockResolvedValue({
      data: { id: COL_ID, name: 'Specs', description: null, documentCount: 0, createdAt: '', updatedAt: '' },
    })
    const patchSpy = vi.spyOn(api, 'patch').mockResolvedValue({
      data: { id: COL_ID, name: 'Specs', description: null, documentCount: 0, createdAt: '', updatedAt: '' },
    })
    const deleteSpy = vi.spyOn(api, 'delete').mockResolvedValue({ status: 204, data: null })

    await createCollection({ name: '  Specs  ', description: '   ' })
    expect(postSpy).toHaveBeenCalledWith('/collections', { name: 'Specs' })

    // Explicit "" clears existing description on the backend (whereas null/omitted preserves it).
    await updateCollection(COL_ID, { description: '   ' })
    expect(patchSpy).toHaveBeenCalledWith(`/collections/${COL_ID}`, { description: '' })

    // Omitting description preserves existing value without sending null.
    await updateCollection(COL_ID, { name: 'Renamed' })
    expect(patchSpy).toHaveBeenLastCalledWith(`/collections/${COL_ID}`, { name: 'Renamed' })

    await expect(updateCollection('bad-id', { name: 'X' })).rejects.toThrow('Invalid collection ID.')
    await deleteCollection(COL_ID)
    expect(deleteSpy).toHaveBeenCalledWith(`/collections/${COL_ID}`)
  })
})

describe('useCollections hooks', () => {
  it('paginates collections beyond 100 with useInfiniteCollections', async () => {
    const getSpy = vi
      .spyOn(api, 'get')
      .mockResolvedValueOnce({
        data: {
          content: [{ id: 'c1', name: 'A', description: null, documentCount: 2, createdAt: '', updatedAt: '' }],
          page: 0,
          size: 100,
          totalElements: 101,
          totalPages: 2,
        },
      })
      .mockResolvedValueOnce({
        data: {
          content: [{ id: 'c2', name: 'B', description: null, documentCount: 0, createdAt: '', updatedAt: '' }],
          page: 1,
          size: 100,
          totalElements: 101,
          totalPages: 2,
        },
      })

    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const { result } = renderHook(() => useInfiniteCollections(), { wrapper: createWrapper(client) })

    await waitFor(() => expect(result.current.collections).toHaveLength(1))
    expect(result.current.hasNextPage).toBe(true)
    expect(result.current.totalElements).toBe(101)

    await act(async () => {
      await result.current.fetchNextPage()
    })

    await waitFor(() => expect(result.current.collections).toHaveLength(2))
    expect(result.current.hasNextPage).toBe(false)
    expect(getSpy).toHaveBeenNthCalledWith(1, '/collections', { params: { page: 0, size: 100, sort: 'name,asc' } })
    expect(getSpy).toHaveBeenNthCalledWith(2, '/collections', { params: { page: 1, size: 100, sort: 'name,asc' } })
  })

  it('invalidates expected query keys after create, update, and delete', async () => {
    vi.spyOn(api, 'post').mockResolvedValue({ data: { id: COL_ID } })
    vi.spyOn(api, 'patch').mockResolvedValue({ data: { id: COL_ID } })
    vi.spyOn(api, 'delete').mockResolvedValue({ status: 204, data: null })

    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const invalidateSpy = vi.spyOn(client, 'invalidateQueries')

    const { result: createRes } = renderHook(() => useCreateCollection(), { wrapper: createWrapper(client) })
    await act(async () => {
      await createRes.current.mutateAsync({ name: 'Legal' })
    })
    expect(invalidateSpy).toHaveBeenCalledWith({ queryKey: collectionKeys.all })

    invalidateSpy.mockClear()
    const { result: updateRes } = renderHook(() => useUpdateCollection(), { wrapper: createWrapper(client) })
    await act(async () => {
      await updateRes.current.mutateAsync({ id: COL_ID, payload: { description: '' } })
    })
    expect(invalidateSpy).toHaveBeenCalledWith({ queryKey: collectionKeys.all })
    expect(invalidateSpy).toHaveBeenCalledWith({ queryKey: documentKeys.all })

    invalidateSpy.mockClear()
    const { result: deleteRes } = renderHook(() => useDeleteCollection(), { wrapper: createWrapper(client) })
    await act(async () => {
      await deleteRes.current.mutateAsync(COL_ID)
    })
    expect(invalidateSpy).toHaveBeenCalledWith({ queryKey: collectionKeys.all })
    expect(invalidateSpy).toHaveBeenCalledWith({ queryKey: documentKeys.all })
  })
})

