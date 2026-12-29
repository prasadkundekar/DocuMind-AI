import { CheckCircle2, FileUp, Loader2, RotateCcw, Trash2, Upload, XCircle } from 'lucide-react'
import { useEffect, useId, useRef, useState, type DragEvent } from 'react'
import { Badge } from '@/components/ui/badge'
import { Button } from '@/components/ui/button'
import { Dialog } from '@/components/ui/dialog'
import { Label } from '@/components/ui/label'
import { Select } from '@/components/ui/select'
import type { CollectionResponse } from '@/features/collections/collectionsApi'
import { cn } from '@/lib/utils'
import { formatFileSize } from './documentFormat'
import type { UploadItem } from './useDocumentUpload'

export interface DocumentUploadDialogProps {
  open: boolean
  onClose: () => void
  collections: CollectionResponse[]
  totalCollections: number
  hasMoreCollections: boolean
  isLoadingMoreCollections: boolean
  onLoadMoreCollections: () => void
  defaultCollectionId: string | null
  defaultCollectionName?: string | null
  items: UploadItem[]
  isUploading: boolean
  onEnqueueFiles: (files: File[] | FileList, collectionId: string | null, collectionName: string | null) => void
  onCancelItem: (id: string) => void
  onRetryItem: (id: string) => void
  onRemoveItem: (id: string) => void
  onClearCompleted: () => void
}

function statusBadge(item: UploadItem) {
  switch (item.status) {
    case 'pending':
      return <Badge variant="neutral">Pending</Badge>
    case 'uploading':
      return <Badge variant="primary">Uploading {item.progress ?? 0}%</Badge>
    case 'validating':
      return <Badge variant="primary">Validating…</Badge>
    case 'cancelling':
      return <Badge variant="warning">Cancelling…</Badge>
    case 'succeeded':
      return (
        <Badge variant="up">
          <CheckCircle2 className="h-3 w-3" aria-hidden="true" />
          Uploaded
        </Badge>
      )
    case 'cancelled':
      return <Badge variant="warning">Cancelled</Badge>
    case 'invalid':
      return <Badge variant="down">Invalid</Badge>
    case 'failed':
      return (
        <Badge variant="down">
          <XCircle className="h-3 w-3" aria-hidden="true" />
          {item.errorStatus ? `Failed (${item.errorStatus})` : 'Failed'}
        </Badge>
      )
  }
}

export function DocumentUploadDialog({
  open,
  onClose,
  collections,
  totalCollections,
  hasMoreCollections,
  isLoadingMoreCollections,
  onLoadMoreCollections,
  defaultCollectionId,
  defaultCollectionName,
  items,
  isUploading,
  onEnqueueFiles,
  onCancelItem,
  onRetryItem,
  onRemoveItem,
  onClearCompleted,
}: DocumentUploadDialogProps) {
  const inputRef = useRef<HTMLInputElement>(null)
  const collectionSelectId = useId()
  const [selectedCollectionId, setSelectedCollectionId] = useState<string>('')
  const [isDragOver, setIsDragOver] = useState(false)

  useEffect(() => {
    if (open) {
      setSelectedCollectionId(defaultCollectionId ?? '')
      setIsDragOver(false)
    }
  }, [open, defaultCollectionId])

  const defaultMissingFromPage =
    defaultCollectionId !== null && !collections.some((c) => c.id === defaultCollectionId)

  function resolveSelectedCollection(): { id: string | null; name: string | null } {
    if (!selectedCollectionId) {
      return { id: null, name: null }
    }
    const found = collections.find((c) => c.id === selectedCollectionId)
    if (found) {
      return { id: found.id, name: found.name }
    }
    if (selectedCollectionId === defaultCollectionId) {
      return { id: defaultCollectionId, name: defaultCollectionName ?? 'Selected collection' }
    }
    return { id: selectedCollectionId, name: null }
  }

  function addFiles(files: FileList | null) {
    if (!files || files.length === 0) {
      return
    }
    const target = resolveSelectedCollection()
    onEnqueueFiles(files, target.id, target.name)
    if (inputRef.current) {
      inputRef.current.value = ''
    }
  }

  function handleDragOver(event: DragEvent<HTMLDivElement>) {
    event.preventDefault()
    setIsDragOver(true)
  }

  function handleDragLeave(event: DragEvent<HTMLDivElement>) {
    if (!event.currentTarget.contains(event.relatedTarget as Node | null)) {
      setIsDragOver(false)
    }
  }

  function handleDrop(event: DragEvent<HTMLDivElement>) {
    event.preventDefault()
    setIsDragOver(false)
    addFiles(event.dataTransfer.files)
  }

  const succeededCount = items.filter((item) => item.status === 'succeeded').length
  const failedCount = items.filter((item) => item.status === 'failed' || item.status === 'invalid').length
  const pendingCount = items.filter((item) => item.status === 'pending').length
  const queueSummary = [
    succeededCount > 0 ? `${succeededCount} uploaded` : null,
    failedCount > 0 ? `${failedCount} failed` : null,
    pendingCount > 0 ? `${pendingCount} pending` : null,
  ]
    .filter(Boolean)
    .join(' · ')

  return (
    <Dialog
      open={open}
      onClose={onClose}
      dismissible={!isUploading}
      className="max-w-xl"
      title="Upload documents"
      description="PDF, DOCX, and TXT files up to 25 MiB each. Files are uploaded sequentially and stored securely — text extraction and AI indexing are not available yet."
    >
      <div className="space-y-4">
        <div className="space-y-1.5">
          <div className="flex items-center justify-between gap-2">
            <Label htmlFor={collectionSelectId}>Assign to collection (optional)</Label>
            {hasMoreCollections ? (
              <Button
                variant="ghost"
                size="sm"
                className="h-7 px-2 text-xs"
                onClick={onLoadMoreCollections}
                disabled={isLoadingMoreCollections}
              >
                {isLoadingMoreCollections ? 'Loading…' : `Load more (${collections.length}/${totalCollections})`}
              </Button>
            ) : null}
          </div>
          <Select
            id={collectionSelectId}
            value={selectedCollectionId}
            onChange={(event) => setSelectedCollectionId(event.target.value)}
          >
            <option value="">Unassigned</option>
            {defaultMissingFromPage && defaultCollectionId ? (
              <option value={defaultCollectionId}>{defaultCollectionName ?? 'Current collection'}</option>
            ) : null}
            {collections.map((collection) => (
              <option key={collection.id} value={collection.id}>
                {collection.name}
              </option>
            ))}
          </Select>
        </div>

        <div
          onDragOver={handleDragOver}
          onDragLeave={handleDragLeave}
          onDrop={handleDrop}
          className={cn(
            'flex flex-col items-center justify-center gap-3 rounded-xl border-2 border-dashed px-4 py-8 text-center transition-colors',
            isDragOver ? 'border-primary bg-primary/5' : 'border-border bg-background/50',
          )}
        >
          <div className="flex h-11 w-11 items-center justify-center rounded-full bg-primary/10 text-primary">
            <FileUp className="h-5 w-5" aria-hidden="true" />
          </div>
          <div className="space-y-1">
            <p className="text-sm font-medium text-foreground">Drag and drop files here</p>
            <p className="text-xs text-muted">or choose PDF, DOCX, or TXT files from your device</p>
          </div>
          <input
            ref={inputRef}
            type="file"
            multiple
            accept=".pdf,.docx,.txt"
            className="hidden"
            aria-label="Choose documents to upload"
            onChange={(event) => addFiles(event.target.files)}
          />
          <Button variant="outline" size="sm" onClick={() => inputRef.current?.click()}>
            <Upload className="h-4 w-4" aria-hidden="true" />
            <span>Choose files</span>
          </Button>
        </div>

        {items.length > 0 ? (
          <div className="space-y-2">
            <div className="flex items-center justify-between gap-2">
              <p className="text-xs font-medium text-muted" role="status" aria-live="polite">
                Upload queue ({items.length}){queueSummary ? ` — ${queueSummary}` : ''}
              </p>
              {succeededCount > 0 ? (
                <Button variant="ghost" size="sm" className="h-7 px-2 text-xs" onClick={onClearCompleted}>
                  Clear completed
                </Button>
              ) : null}
            </div>

            <ul className="max-h-60 space-y-2 overflow-y-auto pr-1" aria-label="Upload queue">
              {items.map((item) => {
                const isActive =
                  item.status === 'uploading' || item.status === 'validating' || item.status === 'cancelling'
                const canCancel = item.status === 'pending' || item.status === 'uploading' || item.status === 'validating'
                const canRetry = item.status === 'failed' || item.status === 'cancelled'
                const canRemove = !isActive

                return (
                  <li key={item.id} className="space-y-2 rounded-lg border border-border bg-background/40 p-3">
                    <div className="flex items-start justify-between gap-2">
                      <div className="min-w-0 flex-1">
                        <p className="truncate text-sm font-medium text-foreground" title={item.file.name}>
                          {item.file.name}
                        </p>
                        <p className="text-xs text-muted">
                          {formatFileSize(item.file.size)} · {item.targetCollectionName ?? 'Unassigned'}
                        </p>
                      </div>
                      <div className="flex shrink-0 items-center gap-1">{statusBadge(item)}</div>
                    </div>

                    {item.status === 'uploading' || item.status === 'validating' ? (
                      <div
                        role="progressbar"
                        aria-label={`Upload progress for ${item.file.name}`}
                        aria-valuemin={0}
                        aria-valuemax={100}
                        aria-valuenow={item.progress !== null ? item.progress : undefined}
                        className="h-1.5 w-full overflow-hidden rounded-full bg-border"
                      >
                        <div
                          className={cn(
                            'h-full bg-primary transition-all',
                            item.progress === null && 'w-1/3 animate-pulse',
                          )}
                          style={item.progress !== null ? { width: `${item.progress}%` } : undefined}
                        />
                      </div>
                    ) : null}

                    {item.status === 'validating' ? (
                      <p className="flex items-center gap-1.5 text-xs text-muted" role="status" aria-live="polite">
                        <Loader2 className="h-3 w-3 animate-spin" aria-hidden="true" />
                        <span>Checking file content and saving securely…</span>
                      </p>
                    ) : null}

                    {item.error ? (
                      <p
                        className={cn(
                          'text-xs',
                          item.status === 'cancelled' ? 'text-muted' : 'text-down',
                        )}
                        role={item.status === 'cancelled' ? 'status' : 'alert'}
                      >
                        {item.error}
                      </p>
                    ) : null}

                    <div className="flex items-center justify-end gap-1">
                      {canCancel ? (
                        <Button
                          variant="outline"
                          size="sm"
                          className="h-7 px-2.5 text-xs"
                          onClick={() => onCancelItem(item.id)}
                        >
                          Cancel
                        </Button>
                      ) : null}
                      {canRetry ? (
                        <Button
                          variant="outline"
                          size="sm"
                          className="h-7 px-2.5 text-xs"
                          onClick={() => onRetryItem(item.id)}
                        >
                          <RotateCcw className="h-3 w-3" aria-hidden="true" />
                          <span>Retry</span>
                        </Button>
                      ) : null}
                      {canRemove ? (
                        <Button
                          variant="ghost"
                          size="icon"
                          className="h-7 w-7 text-muted hover:text-down"
                          aria-label={`Remove ${item.file.name} from queue`}
                          onClick={() => onRemoveItem(item.id)}
                        >
                          <Trash2 className="h-3.5 w-3.5" aria-hidden="true" />
                        </Button>
                      ) : null}
                    </div>
                  </li>
                )
              })}
            </ul>
          </div>
        ) : null}

        <div className="flex items-center justify-end gap-2 pt-2">
          <Button variant="outline" onClick={onClose} disabled={isUploading}>
            {isUploading ? 'Upload in progress…' : 'Done'}
          </Button>
        </div>
      </div>
    </Dialog>
  )
}

