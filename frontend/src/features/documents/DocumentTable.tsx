import { ChevronLeft, ChevronRight, FileText, Upload } from 'lucide-react'
import { Alert } from '@/components/ui/alert'
import { Badge } from '@/components/ui/badge'
import { Button } from '@/components/ui/button'
import { Card } from '@/components/ui/card'
import { Label } from '@/components/ui/label'
import { Select } from '@/components/ui/select'
import { formatDocumentDate, formatFileSize, getMediaTypeLabel, getStatusMeta } from './documentFormat'
import type { DocumentResponse } from './documentsApi'
import { DocumentRowActions } from './DocumentRowActions'

export interface DocumentTableProps {
  documents: DocumentResponse[]
  page: number
  size: number
  totalElements: number
  totalPages: number
  isLoading: boolean
  isFetching: boolean
  isError: boolean
  errorMessage?: string
  hasActiveFilters: boolean
  downloadingId: string | null
  onDownload: (doc: DocumentResponse) => void
  onAssign: (doc: DocumentResponse) => void
  onDetails: (doc: DocumentResponse) => void
  onDelete: (doc: DocumentResponse) => void
  onPageChange: (page: number) => void
  onSizeChange: (size: number) => void
  onRetry: () => void
  onClearFilters: () => void
  onOpenUpload: () => void
}

export function DocumentTable({
  documents,
  page,
  size,
  totalElements,
  totalPages,
  isLoading,
  isFetching,
  isError,
  errorMessage,
  hasActiveFilters,
  downloadingId,
  onDownload,
  onAssign,
  onDetails,
  onDelete,
  onPageChange,
  onSizeChange,
  onRetry,
  onClearFilters,
  onOpenUpload,
}: DocumentTableProps) {
  if (isLoading) {
    return (
      <Card className="p-4" role="status" aria-live="polite" aria-label="Loading documents">
        <div className="space-y-3">
          {[0, 1, 2, 3].map((row) => (
            <div key={row} className="h-12 animate-pulse rounded-lg bg-border/50" />
          ))}
        </div>
      </Card>
    )
  }

  if (isError) {
    return (
      <Card className="space-y-4 p-6 text-center">
        <Alert variant="error" className="justify-center">
          <span>{errorMessage || 'Failed to load documents.'}</span>
        </Alert>
        <div>
          <Button variant="outline" onClick={onRetry}>
            Try again
          </Button>
        </div>
      </Card>
    )
  }

  if (documents.length === 0) {
    const isOutOfRangePage = totalElements > 0 && page > 0
    if (isOutOfRangePage) {
      return (
        <Card className="flex flex-col items-center justify-center gap-3 px-6 py-12 text-center">
          <div className="flex h-12 w-12 items-center justify-center rounded-full bg-primary/10 text-primary">
            <FileText className="h-6 w-6" aria-hidden="true" />
          </div>
          <div className="space-y-1">
            <h2 className="text-base font-semibold text-foreground">This page is out of range</h2>
            <p className="max-w-sm text-sm text-muted">
              There are {totalElements} document{totalElements === 1 ? '' : 's'} matching this view across {totalPages} page{totalPages === 1 ? '' : 's'}.
            </p>
          </div>
          <div className="pt-1">
            <Button variant="outline" onClick={() => onPageChange(0)}>
              Go to first page
            </Button>
          </div>
        </Card>
      )
    }

    return (
      <Card className="flex flex-col items-center justify-center gap-3 px-6 py-12 text-center">
        <div className="flex h-12 w-12 items-center justify-center rounded-full bg-primary/10 text-primary">
          <FileText className="h-6 w-6" aria-hidden="true" />
        </div>
        <div className="space-y-1">
          <h2 className="text-base font-semibold text-foreground">
            {hasActiveFilters ? 'No matching documents' : 'No documents here yet'}
          </h2>
          <p className="max-w-sm text-sm text-muted">
            {hasActiveFilters
              ? 'Try adjusting your search or filter criteria to see more documents.'
              : 'Upload PDF, DOCX, or TXT files up to 25 MiB to store them securely in your workspace.'}
          </p>
        </div>
        <div className="pt-1">
          {hasActiveFilters ? (
            <Button variant="outline" onClick={onClearFilters}>
              Clear filters
            </Button>
          ) : (
            <Button onClick={onOpenUpload}>
              <Upload className="h-4 w-4" aria-hidden="true" />
              <span>Upload documents</span>
            </Button>
          )}
        </div>
      </Card>
    )
  }

  const startItem = totalElements === 0 ? 0 : page * size + 1
  const endItem = Math.min((page + 1) * size, totalElements)

  return (
    <div className={isFetching ? 'space-y-4 opacity-80 transition-opacity' : 'space-y-4'}>
      {/* Laptop/desktop table (compact at lg, full columns at xl) */}
      <Card className="hidden overflow-hidden lg:block">
        <div className="overflow-x-auto">
          <table className="w-full border-collapse text-left text-sm">
            <thead className="border-b border-border bg-background/60 text-xs font-medium tracking-wide text-muted uppercase">
              <tr>
                <th scope="col" className="px-3 py-3">Filename</th>
                <th scope="col" className="px-3 py-3">Collection</th>
                <th scope="col" className="hidden px-3 py-3 xl:table-cell">Type</th>
                <th scope="col" className="px-3 py-3">Size</th>
                <th scope="col" className="px-3 py-3">Status</th>
                <th scope="col" className="hidden px-3 py-3 xl:table-cell">Uploaded</th>
                <th scope="col" className="px-3 py-3 text-right">Actions</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-border">
              {documents.map((doc) => {
                const statusMeta = getStatusMeta(doc.status)
                const typeLabel = getMediaTypeLabel(doc.mediaType)
                return (
                  <tr key={doc.id} className="hover:bg-background/40">
                    <td className="max-w-[200px] px-3 py-3 xl:max-w-[235px]">
                      <button
                        type="button"
                        onClick={() => onDetails(doc)}
                        title={doc.filename}
                        className="flex w-full cursor-pointer items-center gap-2 text-left font-medium text-foreground hover:text-primary focus-visible:outline-2 focus-visible:outline-primary"
                      >
                        <FileText className="h-4 w-4 shrink-0 text-muted" aria-hidden="true" />
                        <span className="truncate">{doc.filename}</span>
                      </button>
                      <p className="mt-0.5 truncate pl-6 text-xs text-muted xl:hidden">
                        {typeLabel} · {formatDocumentDate(doc.createdAt)}
                      </p>
                    </td>
                    <td className="max-w-[130px] px-3 py-3 text-muted xl:max-w-[140px]">
                      <span className="block truncate" title={doc.collectionName ?? 'Unassigned'}>
                        {doc.collectionName ?? 'Unassigned'}
                      </span>
                    </td>
                    <td className="hidden px-3 py-3 xl:table-cell">
                      <Badge variant="neutral">{typeLabel}</Badge>
                    </td>
                    <td className="px-3 py-3 whitespace-nowrap text-muted">{formatFileSize(doc.sizeBytes)}</td>
                    <td className="px-3 py-3">
                      <Badge variant={statusMeta.variant} title={statusMeta.description}>
                        {statusMeta.label}
                      </Badge>
                    </td>
                    <td className="hidden px-3 py-3 whitespace-nowrap text-muted xl:table-cell">
                      {formatDocumentDate(doc.createdAt)}
                    </td>
                    <td className="px-3 py-3">
                      <DocumentRowActions
                        document={doc}
                        isDownloading={downloadingId === doc.id}
                        onDownload={onDownload}
                        onAssign={onAssign}
                        onDetails={onDetails}
                        onDelete={onDelete}
                      />
                    </td>
                  </tr>
                )
              })}
            </tbody>
          </table>
        </div>
      </Card>

      {/* Mobile & tablet card list (up through 1023px) */}
      <ul className="grid gap-3 sm:grid-cols-2 lg:hidden" aria-label="Documents">
        {documents.map((doc) => {
          const statusMeta = getStatusMeta(doc.status)
          return (
            <li key={doc.id} className="min-w-0">
              <Card className="flex h-full flex-col justify-between gap-3 p-4">
                <div className="space-y-2.5">
                  <div className="flex items-start justify-between gap-2">
                    <button
                      type="button"
                      onClick={() => onDetails(doc)}
                      className="flex min-w-0 cursor-pointer items-start gap-2 text-left focus-visible:outline-2 focus-visible:outline-primary"
                    >
                      <FileText className="mt-0.5 h-4 w-4 shrink-0 text-muted" aria-hidden="true" />
                      <span className="text-sm font-medium text-foreground [overflow-wrap:anywhere]">{doc.filename}</span>
                    </button>
                    <Badge variant={statusMeta.variant} className="shrink-0">
                      {statusMeta.label}
                    </Badge>
                  </div>

                  <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-xs text-muted">
                    <span>{getMediaTypeLabel(doc.mediaType)}</span>
                    <span>{formatFileSize(doc.sizeBytes)}</span>
                    <span className="truncate">{doc.collectionName ?? 'Unassigned'}</span>
                    <span>{formatDocumentDate(doc.createdAt)}</span>
                  </div>
                </div>

                <div className="border-t border-border pt-2">
                  <DocumentRowActions
                    document={doc}
                    isDownloading={downloadingId === doc.id}
                    touchFriendly
                    onDownload={onDownload}
                    onAssign={onAssign}
                    onDetails={onDetails}
                    onDelete={onDelete}
                  />
                </div>
              </Card>
            </li>
          )
        })}
      </ul>

      {/* Pagination */}
      <div className="flex flex-wrap items-center justify-between gap-3 text-sm text-muted">
        <p>
          Showing <span className="font-medium text-foreground">{startItem}–{endItem}</span> of{' '}
          <span className="font-medium text-foreground">{totalElements}</span>
        </p>

        <div className="flex flex-wrap items-center gap-3">
          <div className="flex items-center gap-2">
            <Label htmlFor="doc-page-size" className="text-xs font-normal text-muted">
              Per page
            </Label>
            <Select
              id="doc-page-size"
              value={String(size)}
              onChange={(event) => onSizeChange(Number(event.target.value))}
              className="h-8 w-20 px-2 text-xs"
            >
              <option value="10">10</option>
              <option value="20">20</option>
              <option value="50">50</option>
              <option value="100">100</option>
            </Select>
          </div>

          <div className="flex items-center gap-1.5">
            <Button
              variant="outline"
              size="sm"
              disabled={page <= 0}
              onClick={() => onPageChange(page - 1)}
              aria-label="Previous page"
            >
              <ChevronLeft className="h-4 w-4" aria-hidden="true" />
              <span>Prev</span>
            </Button>
            <span className="px-2 text-xs text-foreground">
              Page {totalPages === 0 ? 0 : page + 1} of {totalPages}
            </span>
            <Button
              variant="outline"
              size="sm"
              disabled={page + 1 >= totalPages}
              onClick={() => onPageChange(page + 1)}
              aria-label="Next page"
            >
              <span>Next</span>
              <ChevronRight className="h-4 w-4" aria-hidden="true" />
            </Button>
          </div>
        </div>
      </div>
    </div>
  )
}
