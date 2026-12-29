import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, cleanup, renderHook, waitFor } from '@testing-library/react'
import { AxiosHeaders, type AxiosAdapter, type InternalAxiosRequestConfig } from 'axios'
import type { ReactNode } from 'react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { api, configureAuthInterceptors, setAccessToken } from '@/lib/api'
import { collectionKeys } from '@/features/collections/useCollections'
import {
  assignDocumentCollection,
  buildDocumentQueryParams,
  DocumentDownloadError,
  downloadDocument,
  DOWNLOAD_URL_REVOKE_MS,
  revokeAllPendingDownloadUrls,
  triggerBlobDownload,
  uploadDocument,
  type DocumentResponse,
} from './documentsApi'
import { documentKeys, useAssignDocumentCollection, useDeleteDocument } from './useDocuments'
import { useDocumentUpload } from './useDocumentUpload'

const DOC_ID = '22222222-2222-4222-8222-222222222222'
const COL_ID = '11111111-1111-4111-8111-111111111111'

const SAMPLE_DOC: DocumentResponse = {
  id: DOC_ID,
  collectionId: COL_ID,
  collectionName: 'Contracts',
  filename: 'nda.pdf',
  mediaType: 'application/pdf',
  sizeBytes: 120,
  sha256: 'a'.repeat(64),
  status: 'UPLOADED',
  failureReason: null,
  pageCount: null,
  createdAt: '2026-12-29T10:00:00Z',
  updatedAt: '2026-12-29T10:00:00Z',
}

function createWrapper(client: QueryClient) {
  return ({ children }: { children: ReactNode }) => (
    <QueryClientProvider client={client}>{children}</QueryClientProvider>
  )
}

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason?: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

afterEach(() => {
  cleanup()
  revokeAllPendingDownloadUrls()
  vi.useRealTimers()
  vi.restoreAllMocks()
  setAccessToken(null)
})

describe('documentsApi contracts', () => {
  it('enforces mutual exclusion and validates document list query parameters', () => {
    expect(() => buildDocumentQueryParams({ collectionId: COL_ID, unassigned: true })).toThrow(
      'Cannot combine collectionId and unassigned filters.',
    )
    expect(() => buildDocumentQueryParams({ collectionId: 'not-a-uuid' })).toThrow('Invalid collection ID filter.')
    expect(() => buildDocumentQueryParams({ size: 101 })).toThrow()
    expect(() => buildDocumentQueryParams({ sort: 'storageKey,desc' as never })).toThrow()

    expect(buildDocumentQueryParams({ unassigned: true, q: '  invoice  ', status: 'UPLOADED' })).toEqual({
      page: 0,
      size: 20,
      sort: 'createdAt,desc',
      unassigned: true,
      q: 'invoice',
      status: 'UPLOADED',
    })
  })

  it('sends exact presence-aware PATCH body for assign and unassign', async () => {
    const patchSpy = vi.spyOn(api, 'patch').mockResolvedValue({ data: SAMPLE_DOC })

    await assignDocumentCollection(DOC_ID, COL_ID)
    expect(patchSpy).toHaveBeenCalledWith(`/documents/${DOC_ID}`, { collectionId: COL_ID })

    await assignDocumentCollection(DOC_ID, null)
    expect(patchSpy).toHaveBeenLastCalledWith(`/documents/${DOC_ID}`, { collectionId: null })

    await expect(assignDocumentCollection('bad', COL_ID)).rejects.toThrow('Invalid document ID.')
    await expect(assignDocumentCollection(DOC_ID, 'bad')).rejects.toThrow('Invalid collection ID.')
  })

  it('retries multipart upload on 401 with a brand-new FormData instance', async () => {
    const seen: Array<{ auth: unknown; formData: FormData | null; boundary: string }> = []
    const originalAdapter = api.defaults.adapter

    const mockAdapter: AxiosAdapter = async (config: InternalAxiosRequestConfig) => {
      const headers = AxiosHeaders.from(config.headers)
      seen.push({
        auth: headers.get('Authorization'),
        formData: config.data instanceof FormData ? config.data : null,
        boundary: String(headers.get('Content-Type') ?? ''),
      })
      if (seen.length === 1) {
        return Promise.reject({
          isAxiosError: true,
          config,
          response: { status: 401, data: { detail: 'Expired' }, headers: {}, statusText: 'Unauthorized', config },
        })
      }
      return { data: SAMPLE_DOC, status: 201, statusText: 'Created', headers: {}, config }
    }

    api.defaults.adapter = mockAdapter
    configureAuthInterceptors({ onRefresh: async () => 'refreshed-jwt', onAuthFailure: vi.fn() })
    setAccessToken('old-jwt')

    try {
      const file = new File(['%PDF-1.7'], 'contract.pdf', { type: 'application/pdf' })
      const created = await uploadDocument({ file, collectionId: COL_ID })
      expect(created.id).toBe(DOC_ID)
      expect(seen).toHaveLength(2)
      expect(seen[0].auth).toBe('Bearer old-jwt')
      expect(seen[1].auth).toBe('Bearer refreshed-jwt')
      expect(seen[1].formData).not.toBe(seen[0].formData)
      expect(seen[1].formData?.get('collectionId')).toBe(COL_ID)
      expect(seen[1].boundary).not.toContain('boundary=')
    } finally {
      api.defaults.adapter = originalAdapter
    }
  })

  it('downloads via blob, delays object URL revocation, and parses Blob error details', async () => {
    vi.useFakeTimers()
    const createUrl = vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:mock-url-1')
    const revokeUrl = vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})
    const clickSpy = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})

    const url = triggerBlobDownload(new Blob(['hello'], { type: 'text/plain' }), 'notes.txt')
    expect(url).toBe('blob:mock-url-1')
    expect(createUrl).toHaveBeenCalledTimes(1)
    expect(clickSpy).toHaveBeenCalledTimes(1)
    expect(revokeUrl).not.toHaveBeenCalled()

    vi.advanceTimersByTime(DOWNLOAD_URL_REVOKE_MS - 1)
    expect(revokeUrl).not.toHaveBeenCalled()
    vi.advanceTimersByTime(1)
    expect(revokeUrl).toHaveBeenCalledWith('blob:mock-url-1')

    // Blob problem+json error parsing
    vi.spyOn(api, 'get').mockRejectedValue({
      isAxiosError: true,
      response: {
        status: 404,
        data: new Blob([JSON.stringify({ detail: 'Document not found.' })], { type: 'application/problem+json' }),
        headers: { 'content-type': 'application/problem+json' },
      },
    })

    await expect(downloadDocument(DOC_ID, 'missing.pdf')).rejects.toMatchObject({
      name: DocumentDownloadError.name,
      status: 404,
      message: 'Document not found.',
    })
  })
})

describe('useDocuments mutations', () => {
  it('invalidates both documents and collections on assign and delete', async () => {
    vi.spyOn(api, 'patch').mockResolvedValue({ data: SAMPLE_DOC })
    vi.spyOn(api, 'delete').mockResolvedValue({ status: 204, data: null })

    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const invalidateSpy = vi.spyOn(client, 'invalidateQueries')

    const { result: assignRes } = renderHook(() => useAssignDocumentCollection(), { wrapper: createWrapper(client) })
    await act(async () => {
      await assignRes.current.mutateAsync({ id: DOC_ID, collectionId: null })
    })
    expect(invalidateSpy).toHaveBeenCalledWith({ queryKey: documentKeys.all })
    expect(invalidateSpy).toHaveBeenCalledWith({ queryKey: collectionKeys.all })

    invalidateSpy.mockClear()
    const { result: deleteRes } = renderHook(() => useDeleteDocument(), { wrapper: createWrapper(client) })
    await act(async () => {
      await deleteRes.current.mutateAsync(DOC_ID)
    })
    expect(invalidateSpy).toHaveBeenCalledWith({ queryKey: documentKeys.all })
    expect(invalidateSpy).toHaveBeenCalledWith({ queryKey: collectionKeys.all })
  })
})

describe('useDocumentUpload sequential queue', () => {
  it('uploads strictly sequentially, waits for aborted promise settlement before advancing, and never re-uploads completed items', async () => {
    const first = deferred<{ data: DocumentResponse }>()
    const second = deferred<{ data: DocumentResponse }>()
    const third = deferred<{ data: DocumentResponse }>()
    const callOrder: string[] = []
    let activeRequests = 0
    let maxConcurrent = 0

    const postSpy = vi.spyOn(api, 'post').mockImplementation((_url, data) => {
      const file = (data as FormData).get('file') as File
      callOrder.push(`start:${file.name}`)
      activeRequests += 1
      maxConcurrent = Math.max(maxConcurrent, activeRequests)

      const target = file.name === 'first.pdf' ? first : file.name === 'second.pdf' ? second : third
      return target.promise.finally(() => {
        activeRequests -= 1
        callOrder.push(`end:${file.name}`)
      })
    })

    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const { result } = renderHook(() => useDocumentUpload(), { wrapper: createWrapper(client) })

    act(() => {
      result.current.enqueueFiles([
        new File(['%PDF-1.7'], 'first.pdf', { type: 'application/pdf' }),
        new File(['%PDF-1.7'], 'second.pdf', { type: 'application/pdf' }),
        new File(['%PDF-1.7'], 'third.pdf', { type: 'application/pdf' }),
        new File(['bad'], 'malware.exe', { type: 'application/octet-stream' }),
      ])
    })

    // Only the first request starts; invalid .exe is never sent.
    expect(postSpy).toHaveBeenCalledTimes(1)
    expect(result.current.items[3].status).toBe('invalid')

    // Complete first upload -> second starts.
    await act(async () => {
      first.resolve({ data: { ...SAMPLE_DOC, id: 'd1', filename: 'first.pdf' } })
      await first.promise
    })
    await waitFor(() => expect(postSpy).toHaveBeenCalledTimes(2))
    expect(result.current.items[0].status).toBe('succeeded')

    // Attempt to retry already-succeeded item -> must be a no-op.
    act(() => {
      result.current.retryItem(result.current.items[0].id)
    })
    expect(result.current.items[0].status).toBe('succeeded')

    // Cancel active second upload, but DO NOT settle its promise yet: third must NOT start!
    act(() => {
      result.current.cancelItem(result.current.items[1].id)
    })
    expect(result.current.items[1].status).toBe('cancelling')
    expect(postSpy).toHaveBeenCalledTimes(2)

    // Attempting retry while still cancelling must NOT spawn a duplicate runner.
    act(() => {
      result.current.retryItem(result.current.items[1].id)
    })
    expect(postSpy).toHaveBeenCalledTimes(2)

    // Now settle the aborted second request -> runner marks cancelled and THEN starts third!
    await act(async () => {
      second.reject({ code: 'ERR_CANCELED', isAxiosError: true })
      await second.promise.catch(() => {})
    })
    await waitFor(() => expect(postSpy).toHaveBeenCalledTimes(3))
    expect(result.current.items[1].status).toBe('cancelled')
    expect(result.current.items[0].status).toBe('succeeded')

    await act(async () => {
      third.resolve({ data: { ...SAMPLE_DOC, id: 'd3', filename: 'third.pdf' } })
      await third.promise
    })
    await waitFor(() => expect(result.current.items[2].status).toBe('succeeded'))

    expect(maxConcurrent).toBe(1)
    expect(callOrder).toEqual([
      'start:first.pdf',
      'end:first.pdf',
      'start:second.pdf',
      'end:second.pdf',
      'start:third.pdf',
      'end:third.pdf',
    ])
  })
})
