import { useEffect, useId, useState, type FormEvent } from 'react'
import { Alert } from '@/components/ui/alert'
import { Button } from '@/components/ui/button'
import { Dialog } from '@/components/ui/dialog'
import { Label } from '@/components/ui/label'
import { Select } from '@/components/ui/select'
import type { CollectionResponse } from '@/features/collections/collectionsApi'
import { extractErrorMessage } from '@/lib/api'
import type { DocumentResponse } from './documentsApi'
import { useAssignDocumentCollection } from './useDocuments'

export interface AssignCollectionDialogProps {
  document: DocumentResponse | null
  collections: CollectionResponse[]
  totalCollections: number
  hasMoreCollections: boolean
  isLoadingMoreCollections: boolean
  onLoadMoreCollections: () => void
  onClose: () => void
  onAssigned: (updated: DocumentResponse) => void
}

export function AssignCollectionDialog({
  document,
  collections,
  totalCollections,
  hasMoreCollections,
  isLoadingMoreCollections,
  onLoadMoreCollections,
  onClose,
  onAssigned,
}: AssignCollectionDialogProps) {
  const selectId = useId()
  const assignMutation = useAssignDocumentCollection()
  const [selectedId, setSelectedId] = useState('')
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    if (document) {
      setSelectedId(document.collectionId ?? '')
      setError(null)
    }
  }, [document])

  const currentMissingFromPage =
    document?.collectionId != null && !collections.some((c) => c.id === document.collectionId)

  async function handleSubmit(event: FormEvent) {
    event.preventDefault()
    if (!document) {
      return
    }
    const nextCollectionId = selectedId || null
    if (nextCollectionId === document.collectionId) {
      onClose()
      return
    }

    setError(null)
    try {
      const updated = await assignMutation.mutateAsync({ id: document.id, collectionId: nextCollectionId })
      onAssigned(updated)
      onClose()
    } catch (err) {
      setError(extractErrorMessage(err, 'Failed to update collection assignment.'))
    }
  }

  return (
    <Dialog
      open={document !== null}
      onClose={onClose}
      dismissible={!assignMutation.isPending}
      title="Assign collection"
      description={document ? `Move "${document.filename}" to a collection or leave it unassigned.` : undefined}
    >
      <form onSubmit={(event) => void handleSubmit(event)} className="space-y-4">
        {error ? <Alert variant="error">{error}</Alert> : null}

        <div className="space-y-1.5">
          <div className="flex items-center justify-between gap-2">
            <Label htmlFor={selectId}>Collection</Label>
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
            id={selectId}
            value={selectedId}
            onChange={(event) => setSelectedId(event.target.value)}
            disabled={assignMutation.isPending}
          >
            <option value="">Unassigned</option>
            {currentMissingFromPage && document?.collectionId ? (
              <option value={document.collectionId}>{document.collectionName ?? 'Current collection'}</option>
            ) : null}
            {collections.map((collection) => (
              <option key={collection.id} value={collection.id}>
                {collection.name}
              </option>
            ))}
          </Select>
        </div>

        <div className="flex items-center justify-end gap-2 pt-2">
          <Button variant="outline" onClick={onClose} disabled={assignMutation.isPending}>
            Cancel
          </Button>
          <Button type="submit" disabled={assignMutation.isPending}>
            {assignMutation.isPending ? 'Saving…' : 'Save'}
          </Button>
        </div>
      </form>
    </Dialog>
  )
}

