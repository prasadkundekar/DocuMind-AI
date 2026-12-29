import { useEffect, useState } from 'react'
import { Alert } from '@/components/ui/alert'
import { Button } from '@/components/ui/button'
import { Dialog } from '@/components/ui/dialog'
import { extractErrorMessage } from '@/lib/api'
import type { DocumentResponse } from './documentsApi'
import { useDeleteDocument } from './useDocuments'

export interface DeleteDocumentDialogProps {
  document: DocumentResponse | null
  onClose: () => void
  onDeleted: (deleted: DocumentResponse) => void
}

export function DeleteDocumentDialog({ document, onClose, onDeleted }: DeleteDocumentDialogProps) {
  const deleteMutation = useDeleteDocument()
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    setError(null)
  }, [document])

  async function handleConfirm() {
    if (!document) {
      return
    }
    setError(null)
    try {
      await deleteMutation.mutateAsync(document.id)
      onDeleted(document)
      onClose()
    } catch (err) {
      setError(extractErrorMessage(err, 'Failed to delete document. Please try again.'))
    }
  }

  return (
    <Dialog
      open={document !== null}
      onClose={onClose}
      dismissible={!deleteMutation.isPending}
      title="Delete document?"
      description={document ? `Permanently delete "${document.filename}"?` : undefined}
    >
      <div className="space-y-4">
        {error ? <Alert variant="error">{error}</Alert> : null}

        <p className="text-sm text-muted">
          This removes the document record and its stored file permanently. This action cannot be undone.
        </p>

        <div className="flex items-center justify-end gap-2 pt-2">
          <Button variant="outline" onClick={onClose} disabled={deleteMutation.isPending}>
            Cancel
          </Button>
          <Button
            variant="destructive"
            onClick={() => void handleConfirm()}
            disabled={deleteMutation.isPending}
          >
            {deleteMutation.isPending ? 'Deleting…' : 'Delete document'}
          </Button>
        </div>
      </div>
    </Dialog>
  )
}

