import { Loader2, X } from 'lucide-react'
import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useSearchParams } from 'react-router-dom'
import { AppHeader } from '@/components/layout/AppHeader'
import { Alert } from '@/components/ui/alert'
import { Button } from '@/components/ui/button'
import { Card } from '@/components/ui/card'
import { Dialog } from '@/components/ui/dialog'
import { CollectionFormDialog } from '@/features/collections/CollectionFormDialog'
import type { CollectionResponse } from '@/features/collections/collectionsApi'
import { CollectionSidebar } from '@/features/collections/CollectionSidebar'
import { DeleteCollectionDialog } from '@/features/collections/DeleteCollectionDialog'
import { useInfiniteCollections } from '@/features/collections/useCollections'
import { extractErrorMessage } from '@/lib/api'
import { AssignCollectionDialog } from './AssignCollectionDialog'
import { DeleteDocumentDialog } from './DeleteDocumentDialog'
import { DocumentDetailsDialog } from './DocumentDetailsDialog'
import { downloadDocument, type DocumentListParams, type DocumentResponse } from './documentsApi'
import { DocumentTable } from './DocumentTable'
import { DocumentToolbar } from './DocumentToolbar'
import { DocumentUploadDialog } from './DocumentUploadDialog'
import {
  DEFAULT_DOCUMENT_PAGE_SIZE,
  parseDocumentListSearchParams,
  validateSearchQuery,
  type DocumentScope,
  type DocumentSort,
  type DocumentStatus,
  type SupportedMediaType,
} from './documentValidation'
import { useDocuments } from './useDocuments'
import { useDocumentUpload } from './useDocumentUpload'

interface BannerMessage {
  variant: 'success' | 'error'
  text: string
}

// Cap automatic paging while resolving a deep-linked collection UUID so a stale URL cannot loop endlessly.
const MAX_AUTO_RESOLVE_PAGES = 10

export function DocumentsPage() {
  const [searchParams, setSearchParams] = useSearchParams()
  const searchString = searchParams.toString()
  const parsed = useMemo(() => parseDocumentListSearchParams(searchParams), [searchParams])

  const [searchInput, setSearchInput] = useState(parsed.q)
  const [searchError, setSearchError] = useState<string | null>(null)
  const prevParsedQRef = useRef(parsed.q)
  const [dismissedWarningsKey, setDismissedWarningsKey] = useState<string | null>(null)

  const [banner, setBanner] = useState<BannerMessage | null>(null)
  const [drawerOpen, setDrawerOpen] = useState(false)
  const [uploadOpen, setUploadOpen] = useState(false)
  const [downloadingId, setDownloadingId] = useState<string | null>(null)

  const [collectionFormState, setCollectionFormState] = useState<{
    open: boolean
    collection: CollectionResponse | null
    openedFromDrawer: boolean
  }>({ open: false, collection: null, openedFromDrawer: false })
  const [deletingCollectionState, setDeletingCollectionState] = useState<{
    collection: CollectionResponse | null
    openedFromDrawer: boolean
  }>({ collection: null, openedFromDrawer: false })
  const drawerTriggerRef = useRef<HTMLElement | null>(null)

  const [detailsDoc, setDetailsDoc] = useState<DocumentResponse | null>(null)
  const [assigningDoc, setAssigningDoc] = useState<DocumentResponse | null>(null)
  const [deletingDoc, setDeletingDoc] = useState<DocumentResponse | null>(null)

  // Only resync searchInput when URL `q` genuinely changed (back/forward or Clear filters),
  // never wiping an invalid draft the user is actively editing.
  useEffect(() => {
    if (prevParsedQRef.current !== parsed.q) {
      prevParsedQRef.current = parsed.q
      setSearchInput(parsed.q)
      setSearchError(null)
    }
  }, [parsed.q])

  const updateParams = useCallback(
    (updates: Record<string, string | null | undefined>, replace = false) => {
      setSearchParams(
        (current) => {
          const next = new URLSearchParams(current)
          for (const [key, value] of Object.entries(updates)) {
            if (value === null || value === undefined || value === '') {
              next.delete(key)
            } else {
              next.set(key, value)
            }
          }
          return next
        },
        { replace },
      )
    },
    [setSearchParams],
  )

  // 300 ms debounced search sync: preserve invalid draft & last valid URL/API query.
  useEffect(() => {
    const trimmed = searchInput.trim()
    const validationErr = validateSearchQuery(trimmed)
    setSearchError(validationErr)
    if (validationErr) {
      return
    }
    if (trimmed === parsed.q) {
      return
    }
    const timer = window.setTimeout(() => {
      prevParsedQRef.current = trimmed
      updateParams({ q: trimmed || null, page: null }, true)
    }, 300)
    return () => window.clearTimeout(timer)
  }, [searchInput, parsed.q, updateParams])

  const collectionsQuery = useInfiniteCollections('name,asc')
  const upload = useDocumentUpload()

  const documentParams = useMemo<DocumentListParams>(() => {
    const params: DocumentListParams = {
      page: parsed.page,
      size: parsed.size,
      sort: parsed.sort,
    }
    if (parsed.scope === 'unassigned') {
      params.unassigned = true
    } else if (parsed.scope !== 'all') {
      params.collectionId = parsed.scope
    }
    if (parsed.q) {
      params.q = parsed.q
    }
    if (parsed.status) {
      params.status = parsed.status
    }
    if (parsed.mediaType) {
      params.mediaType = parsed.mediaType
    }
    return params
  }, [parsed])

  const documentsQuery = useDocuments(documentParams)
  const documents = documentsQuery.data?.content ?? []
  const totalElements = documentsQuery.data?.totalElements ?? 0
  const totalPages = documentsQuery.data?.totalPages ?? 0

  const isScopedToCollection = parsed.scope !== 'all' && parsed.scope !== 'unassigned'
  const activeCollection = useMemo(() => {
    if (!isScopedToCollection) {
      return null
    }
    return collectionsQuery.collections.find((c) => c.id === parsed.scope) ?? null
  }, [isScopedToCollection, parsed.scope, collectionsQuery.collections])

  const loadedPageCount = collectionsQuery.data?.pages.length ?? 0
  const shouldAutoResolveCollection =
    isScopedToCollection &&
    !activeCollection &&
    !collectionsQuery.isLoading &&
    !collectionsQuery.isError &&
    collectionsQuery.hasNextPage &&
    loadedPageCount < MAX_AUTO_RESOLVE_PAGES

  useEffect(() => {
    if (shouldAutoResolveCollection && !collectionsQuery.isFetchingNextPage) {
      void collectionsQuery.fetchNextPage()
    }
  }, [shouldAutoResolveCollection, collectionsQuery])

  const isCollectionStillResolving =
    isScopedToCollection &&
    !activeCollection &&
    (collectionsQuery.isLoading || shouldAutoResolveCollection || collectionsQuery.isFetchingNextPage)

  const isCollectionUnresolvedAfterCap =
    isScopedToCollection &&
    !activeCollection &&
    !isCollectionStillResolving &&
    !collectionsQuery.isError &&
    collectionsQuery.hasNextPage

  const isCollectionConfirmedMissing =
    isScopedToCollection &&
    !activeCollection &&
    !isCollectionStillResolving &&
    !collectionsQuery.isError &&
    !collectionsQuery.hasNextPage

  const activeScopeLabel = useMemo(() => {
    if (parsed.scope === 'all') {
      return 'All documents'
    }
    if (parsed.scope === 'unassigned') {
      return 'Unassigned documents'
    }
    if (activeCollection) {
      return activeCollection.name
    }
    if (isCollectionStillResolving) {
      return 'Loading collection…'
    }
    return 'Collection documents'
  }, [parsed.scope, activeCollection, isCollectionStillResolving])

  const hasActiveFilters = Boolean(
    parsed.q || parsed.status || parsed.mediaType || parsed.sort !== 'createdAt,desc',
  )

  function handleSelectScope(scope: DocumentScope) {
    setDrawerOpen(false)
    updateParams({ scope: scope === 'all' ? null : scope, page: null })
  }

  function handleClearFilters() {
    prevParsedQRef.current = ''
    setSearchInput('')
    setSearchError(null)
    updateParams({ q: null, status: null, mediaType: null, sort: null, page: null })
  }

  async function handleDownload(doc: DocumentResponse) {
    setDownloadingId(doc.id)
    setBanner(null)
    try {
      await downloadDocument(doc.id, doc.filename)
    } catch (error) {
      setBanner({
        variant: 'error',
        text: error instanceof Error ? error.message : 'Failed to download document.',
      })
    } finally {
      setDownloadingId(null)
    }
  }

  const showWarnings = parsed.warnings.length > 0 && dismissedWarningsKey !== searchString

  const sidebarProps = {
    collections: collectionsQuery.collections,
    totalElements: collectionsQuery.totalElements,
    isLoading: collectionsQuery.isLoading,
    isError: collectionsQuery.isError,
    errorMessage: collectionsQuery.isError
      ? extractErrorMessage(collectionsQuery.error, 'Failed to load collections.')
      : undefined,
    hasNextPage: collectionsQuery.hasNextPage,
    isFetchingNextPage: collectionsQuery.isFetchingNextPage,
    activeScope: parsed.scope,
    onSelectScope: handleSelectScope,
    onCreate: () => {
      const fromDrawer = drawerOpen
      setDrawerOpen(false)
      setCollectionFormState({ open: true, collection: null, openedFromDrawer: fromDrawer })
    },
    onEdit: (collection: CollectionResponse) => {
      const fromDrawer = drawerOpen
      setDrawerOpen(false)
      setCollectionFormState({ open: true, collection, openedFromDrawer: fromDrawer })
    },
    onDelete: (collection: CollectionResponse) => {
      const fromDrawer = drawerOpen
      setDrawerOpen(false)
      setDeletingCollectionState({ collection, openedFromDrawer: fromDrawer })
    },
    onLoadMore: () => void collectionsQuery.fetchNextPage(),
    onRetry: () => void collectionsQuery.refetch(),
  }

  return (
    <div className="min-h-screen bg-background">
      <AppHeader />

      <div className="mx-auto max-w-7xl px-4 py-6 sm:px-6">
        <div className="grid gap-6 lg:grid-cols-[260px_minmax(0,1fr)]">
          {/* Desktop Collections Sidebar */}
          <div className="hidden lg:block">
            <Card className="sticky top-6 p-4">
              <CollectionSidebar {...sidebarProps} />
            </Card>
          </div>

          {/* Main Documents Area */}
          <main className="min-w-0 space-y-5">
            {showWarnings ? (
              <Alert variant="error" className="items-center justify-between text-xs">
                <span>{parsed.warnings.join(' ')}</span>
                <Button
                  variant="ghost"
                  size="icon"
                  className="h-7 w-7 shrink-0"
                  aria-label="Dismiss filter warnings"
                  onClick={() => setDismissedWarningsKey(searchString)}
                >
                  <X className="h-3.5 w-3.5" aria-hidden="true" />
                </Button>
              </Alert>
            ) : null}

            {isCollectionStillResolving ? (
              <div
                role="status"
                aria-live="polite"
                className="flex items-center gap-2 rounded-lg border border-border bg-surface px-3.5 py-2.5 text-xs text-muted"
              >
                <Loader2 className="h-3.5 w-3.5 animate-spin" aria-hidden="true" />
                <span>Looking up collection details…</span>
              </div>
            ) : isCollectionUnresolvedAfterCap ? (
              <Alert variant="error" className="flex-wrap items-center justify-between gap-2 text-xs">
                <span>This collection has not appeared in the first {collectionsQuery.collections.length} loaded collections yet.</span>
                <div className="flex items-center gap-2">
                  <Button
                    variant="outline"
                    size="sm"
                    onClick={() => void collectionsQuery.fetchNextPage()}
                    disabled={collectionsQuery.isFetchingNextPage}
                  >
                    Load more collections
                  </Button>
                  <Button variant="ghost" size="sm" onClick={() => handleSelectScope('all')}>
                    View all documents
                  </Button>
                </div>
              </Alert>
            ) : isCollectionConfirmedMissing ? (
              <Alert variant="error" className="flex-wrap items-center justify-between gap-2 text-xs">
                <span>This collection could not be found. It may have been deleted or belongs to another account.</span>
                <Button variant="outline" size="sm" onClick={() => handleSelectScope('all')}>
                  Back to all documents
                </Button>
              </Alert>
            ) : null}

            {banner ? (
              <Alert
                variant={banner.variant}
                role={banner.variant === 'success' ? 'status' : 'alert'}
                className="items-center justify-between"
              >
                <span>{banner.text}</span>
                <Button
                  variant="ghost"
                  size="icon"
                  className="h-7 w-7 shrink-0"
                  aria-label="Dismiss notification"
                  onClick={() => setBanner(null)}
                >
                  <X className="h-3.5 w-3.5" aria-hidden="true" />
                </Button>
              </Alert>
            ) : null}

            <DocumentToolbar
              searchInput={searchInput}
              searchError={searchError}
              status={parsed.status}
              mediaType={parsed.mediaType}
              sort={parsed.sort}
              hasActiveFilters={hasActiveFilters}
              activeScopeLabel={activeScopeLabel}
              onSearchChange={setSearchInput}
              onStatusChange={(status: DocumentStatus | undefined) =>
                updateParams({ status: status ?? null, page: null })
              }
              onMediaTypeChange={(mediaType: SupportedMediaType | undefined) =>
                updateParams({ mediaType: mediaType ?? null, page: null })
              }
              onSortChange={(sort: DocumentSort) =>
                updateParams({ sort: sort === 'createdAt,desc' ? null : sort, page: null })
              }
              onClearFilters={handleClearFilters}
              onOpenCollectionsDrawer={() => {
                drawerTriggerRef.current =
                  document.activeElement instanceof HTMLElement ? document.activeElement : null
                setDrawerOpen(true)
              }}
              onOpenUpload={() => setUploadOpen(true)}
            />

            <DocumentTable
              documents={documents}
              page={parsed.page}
              size={parsed.size}
              totalElements={totalElements}
              totalPages={totalPages}
              isLoading={documentsQuery.isLoading}
              isFetching={documentsQuery.isFetching}
              isError={documentsQuery.isError}
              errorMessage={
                documentsQuery.isError
                  ? extractErrorMessage(documentsQuery.error, 'Failed to load documents.')
                  : undefined
              }
              hasActiveFilters={hasActiveFilters}
              downloadingId={downloadingId}
              onDownload={(doc) => void handleDownload(doc)}
              onAssign={(doc) => setAssigningDoc(doc)}
              onDetails={(doc) => setDetailsDoc(doc)}
              onDelete={(doc) => setDeletingDoc(doc)}
              onPageChange={(nextPage) => updateParams({ page: nextPage <= 0 ? null : String(nextPage) })}
              onSizeChange={(nextSize) =>
                updateParams({
                  size: nextSize === DEFAULT_DOCUMENT_PAGE_SIZE ? null : String(nextSize),
                  page: null,
                })
              }
              onRetry={() => void documentsQuery.refetch()}
              onClearFilters={handleClearFilters}
              onOpenUpload={() => setUploadOpen(true)}
            />
          </main>
        </div>
      </div>

      {/* Mobile Collections Drawer */}
      <Dialog
        open={drawerOpen}
        onClose={() => setDrawerOpen(false)}
        title="Collections"
        className="max-w-sm"
      >
        <CollectionSidebar {...sidebarProps} />
      </Dialog>

      {/* Collection Dialogs */}
      <CollectionFormDialog
        open={collectionFormState.open}
        collection={collectionFormState.collection}
        returnFocusRef={collectionFormState.openedFromDrawer ? drawerTriggerRef : undefined}
        onClose={() => setCollectionFormState({ open: false, collection: null, openedFromDrawer: false })}
        onSaved={(saved, mode) => {
          setBanner({
            variant: 'success',
            text:
              mode === 'create'
                ? `Collection "${saved.name}" created.`
                : `Collection "${saved.name}" updated.`,
          })
        }}
      />

      <DeleteCollectionDialog
        collection={deletingCollectionState.collection}
        returnFocusRef={deletingCollectionState.openedFromDrawer ? drawerTriggerRef : undefined}
        onClose={() => setDeletingCollectionState({ collection: null, openedFromDrawer: false })}
        onDeleted={(deleted) => {
          if (parsed.scope === deleted.id) {
            updateParams({ scope: null, page: null })
          }
          setBanner({
            variant: 'success',
            text: `Collection "${deleted.name}" deleted. Its documents are now unassigned.`,
          })
        }}
      />

      {/* Document Dialogs */}
      <DocumentUploadDialog
        open={uploadOpen}
        onClose={() => setUploadOpen(false)}
        collections={collectionsQuery.collections}
        totalCollections={collectionsQuery.totalElements}
        hasMoreCollections={collectionsQuery.hasNextPage}
        isLoadingMoreCollections={collectionsQuery.isFetchingNextPage}
        onLoadMoreCollections={() => void collectionsQuery.fetchNextPage()}
        defaultCollectionId={isScopedToCollection ? parsed.scope : null}
        defaultCollectionName={activeCollection?.name ?? null}
        items={upload.items}
        isUploading={upload.isUploading}
        onEnqueueFiles={upload.enqueueFiles}
        onCancelItem={upload.cancelItem}
        onRetryItem={upload.retryItem}
        onRemoveItem={upload.removeItem}
        onClearCompleted={upload.clearCompleted}
      />

      <DocumentDetailsDialog
        document={detailsDoc}
        isDownloading={detailsDoc !== null && downloadingId === detailsDoc.id}
        onClose={() => setDetailsDoc(null)}
        onDownload={(doc) => void handleDownload(doc)}
        onAssign={(doc) => setAssigningDoc(doc)}
        onDelete={(doc) => setDeletingDoc(doc)}
      />

      <AssignCollectionDialog
        document={assigningDoc}
        collections={collectionsQuery.collections}
        totalCollections={collectionsQuery.totalElements}
        hasMoreCollections={collectionsQuery.hasNextPage}
        isLoadingMoreCollections={collectionsQuery.isFetchingNextPage}
        onLoadMoreCollections={() => void collectionsQuery.fetchNextPage()}
        onClose={() => setAssigningDoc(null)}
        onAssigned={(updated) => {
          setBanner({
            variant: 'success',
            text: updated.collectionName
              ? `"${updated.filename}" moved to "${updated.collectionName}".`
              : `"${updated.filename}" is now unassigned.`,
          })
        }}
      />

      <DeleteDocumentDialog
        document={deletingDoc}
        onClose={() => setDeletingDoc(null)}
        onDeleted={(deleted) => {
          if (documents.length === 1 && parsed.page > 0) {
            updateParams({ page: parsed.page - 1 <= 0 ? null : String(parsed.page - 1) })
          }
          setBanner({
            variant: 'success',
            text: `"${deleted.filename}" deleted.`,
          })
        }}
      />
    </div>
  )
}
