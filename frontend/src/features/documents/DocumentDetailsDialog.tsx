import { Check, Copy, Download, FolderInput, Trash2 } from 'lucide-react'
import { useEffect, useState } from 'react'
import { Alert } from '@/components/ui/alert'
import { Badge } from '@/components/ui/badge'
import { Button } from '@/components/ui/button'
import { Dialog } from '@/components/ui/dialog'
import { formatDocumentDateTime, formatFileSize, getMediaTypeLabel, getStatusMeta } from './documentFormat'
import type { DocumentResponse } from './documentsApi'

export interface DocumentDetailsDialogProps {
  document: DocumentResponse | null
  isDownloading: boolean
  onClose: () => void
  onDownload: (doc: DocumentResponse) => void
  onAssign: (doc: DocumentResponse) => void
  onDelete: (doc: DocumentResponse) => void
}

export function DocumentDetailsDialog({
  document,
  isDownloading,
  onClose,
  onDownload,
  onAssign,
  onDelete,
}: DocumentDetailsDialogProps) {
  const [copiedSha, setCopiedSha] = useState(false)

  useEffect(() => {
    setCopiedSha(false)
  }, [document])

  useEffect(() => {
    if (!copiedSha) {
      return
    }
    const timer = window.setTimeout(() => setCopiedSha(false), 2000)
    return () => window.clearTimeout(timer)
  }, [copiedSha])

  async function handleCopySha() {
    if (!document || !navigator.clipboard?.writeText) {
      return
    }
    try {
      await navigator.clipboard.writeText(document.sha256)
      setCopiedSha(true)
    } catch {
      // Clipboard API can be unavailable in restricted contexts; fail quietly.
    }
  }

  const statusMeta = document ? getStatusMeta(document.status) : null

  return (
    <Dialog
      open={document !== null}
      onClose={onClose}
      className="max-w-lg"
      title="Document details"
    >
      {document && statusMeta ? (
        <div className="space-y-4">
          <div className="space-y-1.5">
            <p className="break-words text-base font-semibold text-foreground">{document.filename}</p>
            <div className="flex flex-wrap items-center gap-2">
              <Badge variant={statusMeta.variant}>{statusMeta.label}</Badge>
              <Badge variant="neutral">{getMediaTypeLabel(document.mediaType)}</Badge>
            </div>
            <p className="text-xs text-muted">{statusMeta.description}</p>
          </div>

          {document.status === 'FAILED' && document.failureReason ? (
            <Alert variant="error" className="text-xs">
              <span>{document.failureReason}</span>
            </Alert>
          ) : null}

          <dl className="divide-y divide-border rounded-lg border border-border bg-background/40 px-4 text-sm">
            <div className="flex items-center justify-between gap-4 py-2.5">
              <dt className="text-muted">Collection</dt>
              <dd className="truncate font-medium text-foreground">{document.collectionName ?? 'Unassigned'}</dd>
            </div>
            <div className="flex items-center justify-between gap-4 py-2.5">
              <dt className="text-muted">File size</dt>
              <dd className="font-medium text-foreground">{formatFileSize(document.sizeBytes)}</dd>
            </div>
            <div className="flex items-center justify-between gap-4 py-2.5">
              <dt className="text-muted">Media type</dt>
              <dd className="truncate text-right text-xs text-foreground" title={document.mediaType}>
                {document.mediaType}
              </dd>
            </div>
            {document.pageCount !== null ? (
              <div className="flex items-center justify-between gap-4 py-2.5">
                <dt className="text-muted">Pages</dt>
                <dd className="font-medium text-foreground">{document.pageCount}</dd>
              </div>
            ) : null}
            <div className="flex items-center justify-between gap-4 py-2.5">
              <dt className="text-muted">Uploaded</dt>
              <dd className="text-right text-foreground">{formatDocumentDateTime(document.createdAt)}</dd>
            </div>
            <div className="flex items-center justify-between gap-4 py-2.5">
              <dt className="text-muted">Last updated</dt>
              <dd className="text-right text-foreground">{formatDocumentDateTime(document.updatedAt)}</dd>
            </div>
            <div className="space-y-1 py-2.5">
              <div className="flex items-center justify-between gap-2">
                <dt className="text-muted">SHA-256 checksum</dt>
                <div className="flex items-center gap-2">
                  <span role="status" aria-live="polite" className="sr-only">
                    {copiedSha ? 'SHA-256 checksum copied.' : ''}
                  </span>
                  <Button variant="ghost" size="sm" className="h-6 px-2 text-xs" onClick={() => void handleCopySha()}>
                    {copiedSha ? (
                      <>
                        <Check className="h-3 w-3" aria-hidden="true" />
                        <span>Copied</span>
                      </>
                    ) : (
                      <>
                        <Copy className="h-3 w-3" aria-hidden="true" />
                        <span>Copy</span>
                      </>
                    )}
                  </Button>
                </div>
              </div>
              <dd className="break-all font-mono text-xs text-foreground">{document.sha256}</dd>
            </div>
          </dl>

          <div className="flex flex-wrap items-center justify-between gap-2 pt-2">
            <Button
              variant="outline"
              size="sm"
              className="text-down hover:bg-down-surface hover:text-down"
              onClick={() => {
                onClose()
                onDelete(document)
              }}
            >
              <Trash2 className="h-4 w-4" aria-hidden="true" />
              <span>Delete</span>
            </Button>

            <div className="flex items-center gap-2">
              <Button
                variant="outline"
                size="sm"
                onClick={() => {
                  onClose()
                  onAssign(document)
                }}
              >
                <FolderInput className="h-4 w-4" aria-hidden="true" />
                <span>Assign</span>
              </Button>
              <Button size="sm" onClick={() => onDownload(document)} disabled={isDownloading}>
                <Download className="h-4 w-4" aria-hidden="true" />
                <span>{isDownloading ? 'Downloading…' : 'Download'}</span>
              </Button>
            </div>
          </div>
        </div>
      ) : null}
    </Dialog>
  )
}

