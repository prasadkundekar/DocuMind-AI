import { useQueryClient } from '@tanstack/react-query'
import axios from 'axios'
import { useCallback, useEffect, useRef, useState } from 'react'
import { collectionKeys } from '@/features/collections/useCollections'
import { extractErrorMessage } from '@/lib/api'
import { uploadDocument, type DocumentResponse } from './documentsApi'
import { validateUploadFile } from './documentValidation'
import { documentKeys } from './useDocuments'

export type UploadItemStatus =
  | 'invalid'
  | 'pending'
  | 'uploading'
  | 'validating'
  | 'cancelling'
  | 'succeeded'
  | 'failed'
  | 'cancelled'

export interface UploadItem {
  id: string
  file: File
  targetCollectionId: string | null
  targetCollectionName: string | null
  status: UploadItemStatus
  progress: number | null
  loadedBytes: number
  totalBytes: number | null
  error: string | null
  errorStatus: number | null
  uploadedDocument: DocumentResponse | null
}

let uploadIdCounter = 0

function createUploadId(): string {
  uploadIdCounter += 1
  return `upload-${Date.now()}-${uploadIdCounter}`
}

function isAbortError(error: unknown, signal: AbortSignal): boolean {
  if (signal.aborted || axios.isCancel(error)) {
    return true
  }
  if (axios.isAxiosError(error) && error.code === 'ERR_CANCELED') {
    return true
  }
  return error instanceof DOMException && error.name === 'AbortError'
}

export function useDocumentUpload() {
  const queryClient = useQueryClient()
  const [items, setItems] = useState<UploadItem[]>([])
  const itemsRef = useRef<UploadItem[]>([])
  const isRunningRef = useRef(false)
  const activeItemIdRef = useRef<string | null>(null)
  const activeControllerRef = useRef<AbortController | null>(null)
  const unmountedRef = useRef(false)

  const commitItems = useCallback((updater: (current: UploadItem[]) => UploadItem[]) => {
    const next = updater(itemsRef.current)
    itemsRef.current = next
    if (!unmountedRef.current) {
      setItems(next)
    }
  }, [])

  const updateItem = useCallback(
    (id: string, patch: Partial<UploadItem>) => {
      commitItems((current) => current.map((item) => (item.id === id ? { ...item, ...patch } : item)))
    },
    [commitItems],
  )

  const startRunner = useCallback(() => {
    if (isRunningRef.current || unmountedRef.current) {
      return
    }
    isRunningRef.current = true

    void (async () => {
      try {
        while (!unmountedRef.current) {
          const next = itemsRef.current.find((item) => item.status === 'pending')
          if (!next) {
            break
          }

          const controller = new AbortController()
          activeItemIdRef.current = next.id
          activeControllerRef.current = controller

          updateItem(next.id, {
            status: 'uploading',
            progress: 0,
            loadedBytes: 0,
            totalBytes: next.file.size,
            error: null,
            errorStatus: null,
          })

          try {
            const uploaded = await uploadDocument({
              file: next.file,
              collectionId: next.targetCollectionId,
              signal: controller.signal,
              onUploadProgress: (event) => {
                if (activeItemIdRef.current !== next.id || controller.signal.aborted || unmountedRef.current) {
                  return
                }
                const total = event.total && event.total > 0 ? event.total : next.file.size
                const loaded = event.loaded ?? 0
                const percent = total > 0 ? Math.min(100, Math.round((loaded / total) * 100)) : null
                updateItem(next.id, {
                  status: percent === 100 ? 'validating' : 'uploading',
                  progress: percent,
                  loadedBytes: loaded,
                  totalBytes: total > 0 ? total : null,
                })
              },
            })

            updateItem(next.id, {
              status: 'succeeded',
              progress: 100,
              loadedBytes: next.file.size,
              totalBytes: next.file.size,
              error: null,
              errorStatus: null,
              uploadedDocument: uploaded,
            })

            void queryClient.invalidateQueries({ queryKey: documentKeys.all })
            void queryClient.invalidateQueries({ queryKey: collectionKeys.all })
          } catch (error) {
            if (isAbortError(error, controller.signal)) {
              updateItem(next.id, {
                status: 'cancelled',
                progress: null,
                error: 'Upload cancelled.',
                errorStatus: null,
              })
            } else {
              const status = axios.isAxiosError(error) ? (error.response?.status ?? null) : null
              const isTimeout = axios.isAxiosError(error) && error.code === 'ECONNABORTED'
              const message = isTimeout
                ? 'Upload timed out. Check your connection and retry.'
                : extractErrorMessage(error, 'Upload failed. Please try again.')
              updateItem(next.id, {
                status: 'failed',
                error: message,
                errorStatus: status,
              })
            }
          } finally {
            // Only clear active references AFTER the Axios promise has fully settled.
            activeItemIdRef.current = null
            activeControllerRef.current = null
          }
        }
      } finally {
        isRunningRef.current = false
        // Handle the edge case where a new pending item was queued right as the loop exited.
        if (!unmountedRef.current && itemsRef.current.some((item) => item.status === 'pending')) {
          startRunner()
        }
      }
    })()
  }, [queryClient, updateItem])

  const enqueueFiles = useCallback(
    (files: File[] | FileList, targetCollectionId: string | null = null, targetCollectionName: string | null = null) => {
      const list = Array.from(files)
      if (list.length === 0) {
        return
      }
      const additions: UploadItem[] = list.map((file) => {
        const validationError = validateUploadFile(file)
        return {
          id: createUploadId(),
          file,
          targetCollectionId,
          targetCollectionName,
          status: validationError ? 'invalid' : 'pending',
          progress: null,
          loadedBytes: 0,
          totalBytes: file.size > 0 ? file.size : null,
          error: validationError,
          errorStatus: null,
          uploadedDocument: null,
        }
      })

      commitItems((current) => [...current, ...additions])
      startRunner()
    },
    [commitItems, startRunner],
  )

  const cancelItem = useCallback(
    (id: string) => {
      const target = itemsRef.current.find((item) => item.id === id)
      if (!target) {
        return
      }
      if (target.status === 'pending') {
        updateItem(id, { status: 'cancelled', progress: null, error: 'Upload cancelled.' })
        return
      }
      if (
        activeItemIdRef.current === id &&
        activeControllerRef.current &&
        (target.status === 'uploading' || target.status === 'validating')
      ) {
        // Mark as cancelling and abort only this request. The sequential runner waits for settlement
        // before starting the next pending item.
        updateItem(id, { status: 'cancelling', error: null })
        activeControllerRef.current.abort()
      }
    },
    [updateItem],
  )

  const retryItem = useCallback(
    (id: string) => {
      const target = itemsRef.current.find((item) => item.id === id)
      // Never reset or re-upload succeeded, invalid, pending, uploading, validating, or cancelling items.
      if (!target || (target.status !== 'failed' && target.status !== 'cancelled')) {
        return
      }
      updateItem(id, {
        status: 'pending',
        progress: null,
        loadedBytes: 0,
        error: null,
        errorStatus: null,
      })
      startRunner()
    },
    [startRunner, updateItem],
  )

  const removeItem = useCallback(
    (id: string) => {
      const target = itemsRef.current.find((item) => item.id === id)
      if (
        !target ||
        target.status === 'uploading' ||
        target.status === 'validating' ||
        target.status === 'cancelling'
      ) {
        return
      }
      commitItems((current) => current.filter((item) => item.id !== id))
    },
    [commitItems],
  )

  const clearCompleted = useCallback(() => {
    commitItems((current) => current.filter((item) => item.status !== 'succeeded'))
  }, [commitItems])

  useEffect(() => {
    unmountedRef.current = false
    return () => {
      unmountedRef.current = true
      activeControllerRef.current?.abort()
    }
  }, [])

  const isUploading = items.some(
    (item) => item.status === 'uploading' || item.status === 'validating' || item.status === 'cancelling',
  )
  const hasPending = items.some((item) => item.status === 'pending')

  return {
    items,
    isUploading,
    hasPending,
    enqueueFiles,
    cancelItem,
    retryItem,
    removeItem,
    clearCompleted,
  }
}

