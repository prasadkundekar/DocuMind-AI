import { useEffect, useId, useState, type FormEvent, type RefObject } from 'react'
import { Alert } from '@/components/ui/alert'
import { Button } from '@/components/ui/button'
import { Dialog } from '@/components/ui/dialog'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Textarea } from '@/components/ui/textarea'
import {
  codePointLength,
  MAX_COLLECTION_DESCRIPTION_CODE_POINTS,
  MAX_COLLECTION_NAME_CODE_POINTS,
  validateCollectionDescription,
  validateCollectionName,
} from '@/features/documents/documentValidation'
import { extractErrorMessage } from '@/lib/api'
import type { CollectionResponse } from './collectionsApi'
import { useCreateCollection, useUpdateCollection } from './useCollections'

export interface CollectionFormDialogProps {
  open: boolean
  collection: CollectionResponse | null
  returnFocusRef?: RefObject<HTMLElement | null>
  onClose: () => void
  onSaved: (saved: CollectionResponse, mode: 'create' | 'edit') => void
}

export function CollectionFormDialog({ open, collection, returnFocusRef, onClose, onSaved }: CollectionFormDialogProps) {
  const isEdit = collection !== null
  const nameId = useId()
  const descId = useId()
  const nameErrorId = useId()
  const descErrorId = useId()

  const createMutation = useCreateCollection()
  const updateMutation = useUpdateCollection()
  const isPending = createMutation.isPending || updateMutation.isPending

  const [name, setName] = useState('')
  const [description, setDescription] = useState('')
  const [nameError, setNameError] = useState<string | null>(null)
  const [descError, setDescError] = useState<string | null>(null)
  const [serverError, setServerError] = useState<string | null>(null)

  useEffect(() => {
    if (open) {
      setName(collection?.name ?? '')
      setDescription(collection?.description ?? '')
      setNameError(null)
      setDescError(null)
      setServerError(null)
    }
  }, [open, collection])

  async function handleSubmit(event: FormEvent) {
    event.preventDefault()
    const nextNameError = validateCollectionName(name)
    const nextDescError = validateCollectionDescription(description)
    setNameError(nextNameError)
    setDescError(nextDescError)
    setServerError(null)

    if (nextNameError || nextDescError) {
      return
    }

    const trimmedName = name.trim()
    const trimmedDesc = description.trim()

    try {
      if (isEdit && collection) {
        const currentDesc = collection.description ?? ''
        const nameChanged = trimmedName !== collection.name
        const descChanged = trimmedDesc !== currentDesc

        if (!nameChanged && !descChanged) {
          onClose()
          return
        }

        const payload: { name?: string; description?: string } = {}
        if (nameChanged) {
          payload.name = trimmedName
        }
        if (descChanged) {
          // Empty string "" explicitly clears description to null on the backend.
          payload.description = trimmedDesc
        }
        const saved = await updateMutation.mutateAsync({ id: collection.id, payload })
        onSaved(saved, 'edit')
      } else {
        const saved = await createMutation.mutateAsync({
          name: trimmedName,
          description: trimmedDesc.length > 0 ? trimmedDesc : undefined,
        })
        onSaved(saved, 'create')
      }
      onClose()
    } catch (error) {
      setServerError(extractErrorMessage(error, 'Failed to save collection. Please try again.'))
    }
  }

  const nameLen = codePointLength(name.trim())
  const descLen = codePointLength(description.trim())

  return (
    <Dialog
      open={open}
      onClose={onClose}
      dismissible={!isPending}
      returnFocusRef={returnFocusRef}
      title={isEdit ? 'Edit collection' : 'Create collection'}
      description={
        isEdit
          ? 'Update the collection name or description. Clear the description field to remove it.'
          : 'Organize your uploaded documents into named collections.'
      }
    >
      <form onSubmit={(event) => void handleSubmit(event)} className="space-y-4" noValidate>
        {serverError ? <Alert variant="error">{serverError}</Alert> : null}

        <div className="space-y-1.5">
          <div className="flex items-center justify-between gap-2">
            <Label htmlFor={nameId}>Collection name</Label>
            <span className="text-xs text-muted">
              {nameLen}/{MAX_COLLECTION_NAME_CODE_POINTS}
            </span>
          </div>
          <Input
            id={nameId}
            value={name}
            onChange={(event) => {
              setName(event.target.value)
              if (nameError) {
                setNameError(null)
              }
            }}
            placeholder="e.g. Contracts, Research Notes"
            disabled={isPending}
            aria-invalid={nameError ? 'true' : undefined}
            aria-describedby={nameError ? nameErrorId : undefined}
          />
          {nameError ? (
            <p id={nameErrorId} className="text-xs text-down">
              {nameError}
            </p>
          ) : null}
        </div>

        <div className="space-y-1.5">
          <div className="flex items-center justify-between gap-2">
            <Label htmlFor={descId}>Description (optional)</Label>
            <span className="text-xs text-muted">
              {descLen}/{MAX_COLLECTION_DESCRIPTION_CODE_POINTS}
            </span>
          </div>
          <Textarea
            id={descId}
            value={description}
            onChange={(event) => {
              setDescription(event.target.value)
              if (descError) {
                setDescError(null)
              }
            }}
            placeholder="Brief note about what belongs in this collection"
            disabled={isPending}
            aria-invalid={descError ? 'true' : undefined}
            aria-describedby={descError ? descErrorId : undefined}
          />
          {descError ? (
            <p id={descErrorId} className="text-xs text-down">
              {descError}
            </p>
          ) : null}
        </div>

        <div className="flex items-center justify-end gap-2 pt-2">
          <Button variant="outline" onClick={onClose} disabled={isPending}>
            Cancel
          </Button>
          <Button type="submit" disabled={isPending}>
            {isPending ? (isEdit ? 'Saving…' : 'Creating…') : isEdit ? 'Save changes' : 'Create collection'}
          </Button>
        </div>
      </form>
    </Dialog>
  )
}

