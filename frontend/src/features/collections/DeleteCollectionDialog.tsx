import { useEffect, useState, type RefObject } from 'react'
import { Alert } from '@/components/ui/alert'
import { Button } from '@/components/ui/button'
import { Dialog } from '@/components/ui/dialog'
import { extractErrorMessage } from '@/lib/api'
import type { CollectionResponse } from './collectionsApi'
import { useDeleteCollection } from './useCollections'

export interface DeleteCollectionDialogProps {
  collection: CollectionResponse | null
  returnFocusRef?: RefObject<HTMLElement | null>
  onClose: () => void
  onDeleted: (deleted: CollectionResponse) => void
}

export function DeleteCollectionDialog({ collection, returnFocusRef, onClose, onDeleted }: DeleteCollectionDialogProps) {
  const deleteMutation = useDeleteCollection()
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    setError(null)
  }, [collection])

  async function handleConfirm() {
    if (!collection) {
      return
    }
    setError(null)
    try {
      await deleteMutation.mutateAsync(collection.id)
      onDeleted(collection)
      onClose()
    } catch (err) {
      setError(extractErrorMessage(err, 'Failed to delete collection. Please try again.'))
    }
  }

  return (
    <Dialog
      open={collection !== null}
      onClose={onClose}
      dismissible={!deleteMutation.isPending}
      returnFocusRef={returnFocusRef}
      title="Delete collection?"
      description={
        collection
          ? `Are you sure you want to delete "${collection.name}"?`
          : undefined
      }
    >
      <div className="space-y-4">
        {error ? <Alert variant="error">{error}</Alert> : null}

        <p className="text-sm text-muted">
          Documents in this collection will <strong className="font-medium text-foreground">not</strong> be deleted.
          {collection && collection.documentCount > 0
            ? ` All ${collection.documentCount} document${collection.documentCount === 1 ? '' : 's'} will move to Unassigned.`
            : ' You can recreate this collection at any time.'}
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
            {deleteMutation.isPending ? 'Deleting…' : 'Delete collection'}
          </Button>
        </div>
      </div>
    </Dialog>
  )
}

