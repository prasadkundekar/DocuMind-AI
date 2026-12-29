import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { collectionKeys } from '@/features/collections/useCollections'
import {
  assignDocumentCollection,
  deleteDocument,
  listDocuments,
  type DocumentListParams,
} from './documentsApi'

export const documentKeys = {
  all: ['documents'] as const,
  list: (params: DocumentListParams) => ['documents', 'list', params] as const,
  detail: (id: string) => ['documents', 'detail', id] as const,
}

export function useDocuments(params: DocumentListParams) {
  return useQuery({
    queryKey: documentKeys.list(params),
    queryFn: () => listDocuments(params),
    placeholderData: keepPreviousData,
    staleTime: 15_000,
  })
}

export function useAssignDocumentCollection() {
  const queryClient = useQueryClient()
  return useMutation({
    mutationFn: ({ id, collectionId }: { id: string; collectionId: string | null }) =>
      assignDocumentCollection(id, collectionId),
    onSuccess: () => {
      void queryClient.invalidateQueries({ queryKey: documentKeys.all })
      void queryClient.invalidateQueries({ queryKey: collectionKeys.all })
    },
  })
}

export function useDeleteDocument() {
  const queryClient = useQueryClient()
  return useMutation({
    mutationFn: (id: string) => deleteDocument(id),
    onSuccess: () => {
      void queryClient.invalidateQueries({ queryKey: documentKeys.all })
      void queryClient.invalidateQueries({ queryKey: collectionKeys.all })
    },
  })
}

