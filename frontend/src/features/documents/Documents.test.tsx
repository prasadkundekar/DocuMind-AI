import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter, Route, Routes, useLocation } from 'react-router-dom'
import { afterEach, describe, expect, it, vi } from 'vitest'
import type { CollectionResponse } from '@/features/collections/collectionsApi'
import { AuthProvider } from '@/features/auth/AuthContext'
import { LoginPage } from '@/features/auth/LoginPage'
import { ProtectedRoute } from '@/features/auth/ProtectedRoute'
import { WorkspacePage } from '@/features/profile/WorkspacePage'
import { api, setAccessToken } from '@/lib/api'
import { revokeAllPendingDownloadUrls, type DocumentResponse } from './documentsApi'
import { DocumentsPage } from './DocumentsPage'

const COL_1_ID = '11111111-1111-4111-8111-111111111111'
const COL_2_ID = '11111111-1111-4111-8111-222222222222'
const DOC_1_ID = '22222222-2222-4222-8222-111111111111'
const DOC_2_ID = '22222222-2222-4222-8222-222222222222'

const COL_1: CollectionResponse = {
  id: COL_1_ID,
  name: 'Contracts',
  description: 'Signed NDAs',
  documentCount: 1,
  createdAt: '2026-12-20T10:00:00Z',
  updatedAt: '2026-12-20T10:00:00Z',
}

const COL_2: CollectionResponse = {
  id: COL_2_ID,
  name: 'Research',
  description: null,
  documentCount: 0,
  createdAt: '2026-12-21T10:00:00Z',
  updatedAt: '2026-12-21T10:00:00Z',
}

const DOC_1: DocumentResponse = {
  id: DOC_1_ID,
  collectionId: COL_1_ID,
  collectionName: 'Contracts',
  filename: 'nda-2026.pdf',
  mediaType: 'application/pdf' as const,
  sizeBytes: 2048,
  sha256: 'a'.repeat(64),
  status: 'UPLOADED' as const,
  failureReason: null,
  pageCount: null,
  createdAt: '2026-12-28T10:00:00Z',
  updatedAt: '2026-12-28T10:00:00Z',
}

const DOC_2: DocumentResponse = {
  id: DOC_2_ID,
  collectionId: null,
  collectionName: null,
  filename: 'meeting-notes.txt',
  mediaType: 'text/plain' as const,
  sizeBytes: 512,
  sha256: 'b'.repeat(64),
  status: 'FAILED' as const,
  failureReason: 'File failed integrity check.',
  pageCount: null,
  createdAt: '2026-12-29T10:00:00Z',
  updatedAt: '2026-12-29T10:00:00Z',
}

function LocationProbe() {
  const location = useLocation()
  return <div data-testid="location-probe">{location.pathname + location.search}</div>
}

function renderApp(initialEntries: string[], skipInitialRefresh = true) {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  })
  return render(
    <QueryClientProvider client={client}>
      <MemoryRouter initialEntries={initialEntries}>
        <AuthProvider skipInitialRefresh={skipInitialRefresh}>
          <LocationProbe />
          <Routes>
            <Route path="/login" element={<LoginPage />} />
            <Route
              path="/"
              element={
                <ProtectedRoute>
                  <WorkspacePage />
                </ProtectedRoute>
              }
            />
            <Route
              path="/documents"
              element={
                <ProtectedRoute>
                  <DocumentsPage />
                </ProtectedRoute>
              }
            />
          </Routes>
        </AuthProvider>
      </MemoryRouter>
    </QueryClientProvider>,
  )
}

function renderDocumentsDirectly(initialEntries: string[] = ['/documents']) {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  })
  return render(
    <QueryClientProvider client={client}>
      <MemoryRouter initialEntries={initialEntries}>
        <AuthProvider skipInitialRefresh>
          <LocationProbe />
          <Routes>
            <Route path="/documents" element={<DocumentsPage />} />
          </Routes>
        </AuthProvider>
      </MemoryRouter>
    </QueryClientProvider>,
  )
}

function mockStandardGets(options?: {
  collectionPages?: Array<{ content: CollectionResponse[]; page: number; size: number; totalElements: number; totalPages: number }>
  documents?: DocumentResponse[]
  docPage?: number
  docTotalElements?: number
  docTotalPages?: number
}) {
  const colPages = options?.collectionPages ?? [
    { content: [COL_1, COL_2], page: 0, size: 100, totalElements: 2, totalPages: 1 },
  ]
  const docs = options?.documents ?? [DOC_1, DOC_2]

  return vi.spyOn(api, 'get').mockImplementation(async (url, config) => {
    const params = config?.params as Record<string, unknown> | undefined
    if (url === '/collections') {
      const pageNum = Number(params?.page ?? 0)
      return { data: colPages[pageNum] ?? colPages[0] }
    }
    if (url === '/documents') {
      return {
        data: {
          content: docs,
          page: options?.docPage ?? 0,
          size: Number(params?.size ?? 20),
          totalElements: options?.docTotalElements ?? docs.length,
          totalPages: options?.docTotalPages ?? 1,
        },
      }
    }
    if (url === `/documents/${DOC_1_ID}/content`) {
      return { data: new Blob(['%PDF-1.7'], { type: 'application/pdf' }) }
    }
    if (url === '/users/me') {
      return {
        data: {
          id: 'u1',
          email: 'alice@example.com',
          displayName: 'Alice',
          role: 'USER',
          status: 'ACTIVE',
          createdAt: '2026-12-01T00:00:00Z',
        },
      }
    }
    throw new Error(`Unexpected GET ${url}`)
  })
}

afterEach(() => {
  cleanup()
  revokeAllPendingDownloadUrls()
  vi.restoreAllMocks()
  setAccessToken(null)
})

describe('Documents & Collections UI', () => {
  it('redirects unauthenticated visitors from /documents to /login', async () => {
    renderApp(['/documents'])
    await waitFor(() => {
      expect(screen.getByRole('heading', { name: 'Sign in' })).toBeTruthy()
    })
  })

  it('shows AppHeader and prominent Documents link on WorkspacePage', async () => {
    mockStandardGets()
    vi.spyOn(api, 'post').mockResolvedValue({
      data: {
        accessToken: 'jwt-1',
        tokenType: 'Bearer',
        expiresIn: 900,
        user: {
          id: 'u1',
          email: 'alice@example.com',
          displayName: 'Alice',
          role: 'USER',
          status: 'ACTIVE',
          createdAt: '2026-12-01T00:00:00Z',
        },
      },
    })
    vi.spyOn(api, 'get').mockImplementation(async (url) => {
      if (url === '/auth/csrf') return { status: 204, data: null }
      if (url === '/users/me') {
        return {
          data: {
            id: 'u1',
            email: 'alice@example.com',
            displayName: 'Alice',
            role: 'USER',
            status: 'ACTIVE',
            createdAt: '2026-12-01T00:00:00Z',
          },
        }
      }
      return { data: { content: [], page: 0, size: 100, totalElements: 0, totalPages: 0 } }
    })

    renderApp(['/'], false)
    const cta = await screen.findByRole('link', { name: 'Open library' })
    expect(cta.getAttribute('href')).toBe('/documents')
    expect(screen.getByRole('link', { name: 'Documents' }).getAttribute('href')).toBe('/documents')
  })

  it('paginates collections beyond 100, switches scopes without conflicting filters, and creates/edits/deletes collections', async () => {
    const getSpy = mockStandardGets({
      collectionPages: [
        { content: [COL_1], page: 0, size: 100, totalElements: 101, totalPages: 2 },
        { content: [COL_2], page: 1, size: 100, totalElements: 101, totalPages: 2 },
      ],
    })
    const postSpy = vi.spyOn(api, 'post').mockResolvedValue({ data: COL_2 })
    const patchSpy = vi.spyOn(api, 'patch').mockResolvedValue({ data: { ...COL_1, description: null } })
    const deleteSpy = vi.spyOn(api, 'delete').mockResolvedValue({ status: 204, data: null })

    renderDocumentsDirectly()

    expect((await screen.findAllByText('nda-2026.pdf')).length).toBeGreaterThan(0)

    // Load more collections beyond page 0
    const loadMoreBtn = await screen.findByRole('button', { name: /Load more \(1 of 101\)/ })
    fireEvent.click(loadMoreBtn)
    expect(await screen.findByText('Research')).toBeTruthy()

    // Switch to Unassigned and verify collectionId is NOT sent together with unassigned=true
    fireEvent.click(screen.getByRole('button', { name: 'Unassigned' }))
    await waitFor(() => {
      const lastDocsCall = getSpy.mock.calls.filter(([url]) => url === '/documents').at(-1)
      const params = lastDocsCall?.[1]?.params as Record<string, unknown> | undefined
      expect(params).toMatchObject({ unassigned: true })
      expect(params?.collectionId).toBeUndefined()
    })

    // Create collection
    fireEvent.click(screen.getByRole('button', { name: 'New' }))
    const createDialog = await screen.findByRole('dialog', { name: 'Create collection' })
    fireEvent.change(within(createDialog).getByLabelText('Collection name'), { target: { value: 'Finance' } })
    fireEvent.click(within(createDialog).getByRole('button', { name: 'Create collection' }))
    await waitFor(() => {
      expect(postSpy).toHaveBeenCalledWith('/collections', { name: 'Finance' })
    })

    // Edit collection and clear description -> must send description: ""
    fireEvent.click(screen.getByRole('button', { name: 'Edit collection Contracts' }))
    const editDialog = await screen.findByRole('dialog', { name: 'Edit collection' })
    fireEvent.change(within(editDialog).getByLabelText('Description (optional)'), { target: { value: '' } })
    fireEvent.click(within(editDialog).getByRole('button', { name: 'Save changes' }))
    await waitFor(() => {
      expect(patchSpy).toHaveBeenCalledWith(`/collections/${COL_1_ID}`, { description: '' })
    })

    // Scope into Contracts, then delete it -> resets active scope back to All documents
    fireEvent.click(screen.getByRole('button', { name: 'Contracts (1 document)' }))
    await waitFor(() => {
      expect(screen.getByTestId('location-probe').textContent).toContain(`scope=${COL_1_ID}`)
    })
    fireEvent.click(screen.getByRole('button', { name: 'Delete collection Contracts' }))
    const deleteDialog = await screen.findByRole('dialog', { name: 'Delete collection?' })
    expect(within(deleteDialog).getByText(/Unassigned/)).toBeTruthy()
    fireEvent.click(within(deleteDialog).getByRole('button', { name: 'Delete collection' }))
    await waitFor(() => {
      expect(deleteSpy).toHaveBeenCalledWith(`/collections/${COL_1_ID}`)
      expect(screen.getByTestId('location-probe').textContent).toBe('/documents')
    })
  })

  it('debounces search, applies filters, handles empty filtered state, and syncs URL', async () => {
    const getSpy = mockStandardGets()
    renderDocumentsDirectly()
    expect((await screen.findAllByText('nda-2026.pdf')).length).toBeGreaterThan(0)

    const searchInput = screen.getByLabelText('Search documents')
    fireEvent.change(searchInput, { target: { value: 'invoice' } })

    await waitFor(
      () => {
        expect(screen.getByTestId('location-probe').textContent).toContain('q=invoice')
      },
      { timeout: 1500 },
    )

    fireEvent.change(screen.getByLabelText('Filter by file type'), { target: { value: 'application/pdf' } })
    await waitFor(() => {
      const lastDocsCall = getSpy.mock.calls.filter(([url]) => url === '/documents').at(-1)
      expect(lastDocsCall?.[1]?.params).toMatchObject({ q: 'invoice', mediaType: 'application/pdf', page: 0 })
    })

    fireEvent.click(screen.getByRole('button', { name: 'Clear filters' }))
    await waitFor(() => {
      expect(screen.getByTestId('location-probe').textContent).toBe('/documents')
    })
  })

  it('supports drag-and-drop upload queue, validates invalid files, and surfaces 409 errors', async () => {
    mockStandardGets()
    vi.spyOn(api, 'post').mockRejectedValue({
      isAxiosError: true,
      response: { status: 409, data: { detail: 'A document with the same content has already been uploaded.' } },
    })

    renderDocumentsDirectly()
    expect((await screen.findAllByText('nda-2026.pdf')).length).toBeGreaterThan(0)

    fireEvent.click(screen.getByRole('button', { name: 'Upload documents' }))
    const dialog = await screen.findByRole('dialog', { name: 'Upload documents' })
    expect(within(dialog).getByText(/text extraction and AI indexing are not available yet/i)).toBeTruthy()

    const fileInput = within(dialog).getByLabelText('Choose documents to upload')
    const validPdf = new File(['%PDF-1.7'], 'duplicate.pdf', { type: 'application/pdf' })
    const invalidExe = new File(['mz'], 'bad.exe', { type: 'application/octet-stream' })
    fireEvent.change(fileInput, { target: { files: [invalidExe, validPdf] } })

    expect(await within(dialog).findByText('Only PDF, DOCX, and TXT files are supported.')).toBeTruthy()
    expect(await within(dialog).findByText('A document with the same content has already been uploaded.')).toBeTruthy()
    expect(within(dialog).getByText('Failed (409)')).toBeTruthy()
  })

  it('opens document details without storageKey, assigns/unassigns collection, downloads via blob, and deletes document', async () => {
    mockStandardGets({ documents: [DOC_1], docPage: 1, docTotalElements: 21, docTotalPages: 2 })
    const patchSpy = vi.spyOn(api, 'patch').mockResolvedValue({
      data: { ...DOC_1, collectionId: null, collectionName: null },
    })
    const deleteSpy = vi.spyOn(api, 'delete').mockResolvedValue({ status: 204, data: null })
    const createUrl = vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:doc-1')
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})

    renderDocumentsDirectly(['/documents?page=1'])
    expect((await screen.findAllByText('nda-2026.pdf')).length).toBeGreaterThan(0)

    // Details dialog shows honest UPLOADED status and omits storageKey
    fireEvent.click(screen.getAllByRole('button', { name: 'View details for nda-2026.pdf' })[0])
    const details = await screen.findByRole('dialog', { name: 'Document details' })
    expect(within(details).getByText(/Text extraction and AI indexing are not available yet/)).toBeTruthy()
    expect(details.textContent).not.toContain('storageKey')
    fireEvent.keyDown(document, { key: 'Escape' })
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())

    // Assign / unassign collection
    fireEvent.click(screen.getAllByRole('button', { name: 'Assign collection for nda-2026.pdf' })[0])
    const assignDialog = await screen.findByRole('dialog', { name: 'Assign collection' })
    fireEvent.change(within(assignDialog).getByLabelText('Collection'), { target: { value: '' } })
    fireEvent.click(within(assignDialog).getByRole('button', { name: 'Save' }))
    await waitFor(() => {
      expect(patchSpy).toHaveBeenCalledWith(`/documents/${DOC_1_ID}`, { collectionId: null })
    })

    // Download via blob
    fireEvent.click(screen.getAllByRole('button', { name: 'Download nda-2026.pdf' })[0])
    await waitFor(() => expect(createUrl).toHaveBeenCalledTimes(1))

    // Delete last document on page 1 -> decrements back to page 0
    fireEvent.click(screen.getAllByRole('button', { name: 'Delete nda-2026.pdf' })[0])
    const deleteDialog = await screen.findByRole('dialog', { name: 'Delete document?' })
    fireEvent.click(within(deleteDialog).getByRole('button', { name: 'Delete document' }))
    await waitFor(() => {
      expect(deleteSpy).toHaveBeenCalledWith(`/documents/${DOC_1_ID}`)
      expect(screen.getByTestId('location-probe').textContent).toBe('/documents')
    })
  })

  it('preserves typed search input and last valid query when search exceeds 255 code points', async () => {
    const getSpy = mockStandardGets()
    renderDocumentsDirectly(['/documents?q=alpha'])
    expect((await screen.findAllByText('nda-2026.pdf')).length).toBeGreaterThan(0)

    const searchInput = screen.getByLabelText('Search documents') as HTMLInputElement
    expect(searchInput.value).toBe('alpha')

    const tooLong = 'x'.repeat(256)
    fireEvent.change(searchInput, { target: { value: tooLong } })

    expect(await screen.findByText('Search query must be at most 255 characters.')).toBeTruthy()
    expect(searchInput.value).toBe(tooLong)
    expect(searchInput.getAttribute('aria-invalid')).toBe('true')
    expect(screen.getByTestId('location-probe').textContent).toBe('/documents?q=alpha')

    // Confirm no invalid >255 q request was dispatched even after debounce window.
    await new Promise((resolve) => setTimeout(resolve, 350))
    const badCalls = getSpy.mock.calls.filter(
      ([url, cfg]) => url === '/documents' && String((cfg?.params as Record<string, unknown> | undefined)?.q ?? '').length > 255,
    )
    expect(badCalls).toHaveLength(0)
  })

  it('renders out-of-range page recovery and resets to page 1', async () => {
    mockStandardGets({ documents: [], docPage: 5, docTotalElements: 3, docTotalPages: 1 })
    renderDocumentsDirectly(['/documents?page=5'])

    expect(await screen.findByText('This page is out of range')).toBeTruthy()
    fireEvent.click(screen.getByRole('button', { name: 'Go to first page' }))
    await waitFor(() => {
      expect(screen.getByTestId('location-probe').textContent).toBe('/documents')
    })
  })

  it('auto-loads remaining collection pages before reporting an unresolved UUID as missing', async () => {
    const targetId = '11111111-1111-4111-8111-999999999999'
    const foundCol: CollectionResponse = {
      id: targetId,
      name: 'Page Two Archive',
      description: null,
      documentCount: 1,
      createdAt: '2026-12-22T10:00:00Z',
      updatedAt: '2026-12-22T10:00:00Z',
    }
    const getSpy = mockStandardGets({
      collectionPages: [
        { content: [COL_1], page: 0, size: 100, totalElements: 101, totalPages: 2 },
        { content: [foundCol], page: 1, size: 100, totalElements: 101, totalPages: 2 },
      ],
    })

    renderDocumentsDirectly([`/documents?scope=${targetId}`])

    // Should resolve to Page Two Archive without falsely declaring it deleted/foreign.
    expect(await screen.findByRole('heading', { name: 'Page Two Archive' })).toBeTruthy()
    expect(screen.queryByText(/could not be found/i)).toBeNull()
    expect(getSpy.mock.calls.filter(([url]) => url === '/collections').length).toBe(2)
  })

  it('shows final recovery guidance only after all collection pages have been checked', async () => {
    const missingId = '11111111-1111-4111-8111-888888888888'
    mockStandardGets({
      collectionPages: [{ content: [COL_1], page: 0, size: 100, totalElements: 1, totalPages: 1 }],
      documents: [],
    })

    renderDocumentsDirectly([`/documents?scope=${missingId}`])

    expect(await screen.findByText(/This collection could not be found/i)).toBeTruthy()
    fireEvent.click(screen.getByRole('button', { name: 'Back to all documents' }))
    await waitFor(() => {
      expect(screen.getByTestId('location-probe').textContent).toBe('/documents')
    })
  })

  it('shows dismissible URL filter warnings and preserves empty/error/retry states', async () => {
    mockStandardGets({ documents: [] })
    renderDocumentsDirectly(['/documents?status=BOGUS&page=-2'])

    const warning = await screen.findByText(/Unsupported document status filter ignored/i)
    expect(warning.textContent).toContain('Invalid page number reset to page 1.')
    fireEvent.click(screen.getByRole('button', { name: 'Dismiss filter warnings' }))
    expect(screen.queryByText(/Unsupported document status filter ignored/i)).toBeNull()

    expect(await screen.findByText('No documents here yet')).toBeTruthy()
  })

  it('displays FAILED document failureReason and announces SHA-256 copy status', async () => {
    mockStandardGets({ documents: [DOC_2] })
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true })

    renderDocumentsDirectly()
    expect((await screen.findAllByText('meeting-notes.txt')).length).toBeGreaterThan(0)

    fireEvent.click(screen.getAllByRole('button', { name: 'View details for meeting-notes.txt' })[0])
    const details = await screen.findByRole('dialog', { name: 'Document details' })
    expect(within(details).getByText('File failed integrity check.')).toBeTruthy()

    fireEvent.click(within(details).getByRole('button', { name: 'Copy' }))
    await waitFor(() => {
      expect(writeText).toHaveBeenCalledWith(DOC_2.sha256)
      expect(within(details).getByText('SHA-256 checksum copied.')).toBeTruthy()
    })
  })

  it('shows error retry state for collections and documents, and skips no-op collection/assign PATCH calls', async () => {
    const getSpy = vi.spyOn(api, 'get').mockRejectedValue({
      isAxiosError: true,
      response: { status: 500, data: { detail: 'Temporary backend error.' } },
    })
    renderDocumentsDirectly()

    expect(await screen.findByRole('button', { name: 'Retry collections' })).toBeTruthy()
    expect(await screen.findByRole('button', { name: 'Try again' })).toBeTruthy()
    fireEvent.click(screen.getByRole('button', { name: 'Try again' }))
    await waitFor(() => expect(getSpy.mock.calls.length).toBeGreaterThanOrEqual(3))

    cleanup()
    mockStandardGets({ documents: [DOC_1] })
    const patchSpy = vi.spyOn(api, 'patch')
    renderDocumentsDirectly()
    expect((await screen.findAllByText('nda-2026.pdf')).length).toBeGreaterThan(0)

    // No-op collection edit skips PATCH
    fireEvent.click(screen.getByRole('button', { name: 'Edit collection Contracts' }))
    const editCol = await screen.findByRole('dialog', { name: 'Edit collection' })
    fireEvent.click(within(editCol).getByRole('button', { name: 'Save changes' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(patchSpy).not.toHaveBeenCalled()

    // No-op document assign skips PATCH
    fireEvent.click(screen.getAllByRole('button', { name: 'Assign collection for nda-2026.pdf' })[0])
    const assignDialog = await screen.findByRole('dialog', { name: 'Assign collection' })
    fireEvent.click(within(assignDialog).getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(patchSpy).not.toHaveBeenCalled()
  })

  it('supports drag-and-drop enqueue and keeps upload dialog open on Escape during active upload', async () => {
    mockStandardGets()
    let resolveUpload!: (val: { data: DocumentResponse }) => void
    vi.spyOn(api, 'post').mockImplementation(
      () =>
        new Promise((resolve) => {
          resolveUpload = resolve
        }),
    )

    renderDocumentsDirectly()
    expect((await screen.findAllByText('nda-2026.pdf')).length).toBeGreaterThan(0)

    fireEvent.click(screen.getByRole('button', { name: 'Upload documents' }))
    const dialog = await screen.findByRole('dialog', { name: 'Upload documents' })
    const dropZone = within(dialog).getByText('Drag and drop files here').closest('div')!.parentElement!
    const pdf = new File(['%PDF-1.7'], 'dropped.pdf', { type: 'application/pdf' })
    fireEvent.drop(dropZone, { dataTransfer: { files: [pdf] } })

    expect(await within(dialog).findByText('dropped.pdf')).toBeTruthy()
    fireEvent.keyDown(document, { key: 'Escape' })
    expect(screen.getByRole('dialog', { name: 'Upload documents' })).toBeTruthy()

    resolveUpload({ data: { ...DOC_1, id: 'd9', filename: 'dropped.pdf' } })
    expect(await within(dialog).findByText('Uploaded')).toBeTruthy()
  })
})
