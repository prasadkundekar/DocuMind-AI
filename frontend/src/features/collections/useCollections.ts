import { useInfiniteQuery, useMutation, useQueryClient } from '@tanstack/react-query'
import { documentKeys } from '@/features/documents/useDocuments'
import {
  createCollection,
  DEFAULT_COLLECTION_PAGE_SIZE,
  deleteCollection,
  listCollections,
  updateCollection,
  type CollectionResponse,
  type CollectionSort,
  type CreateCollectionPayload,
  type UpdateCollectionPayload,
} from './collectionsApi'

export const collectionKeys = {
  all: ['collections'] as const,
  infinite: (sort: CollectionSort = 'name,asc') => ['collections', 'infinite', { sort }] as const,
}

export function useInfiniteCollections(sort: CollectionSort = 'name,asc') {
  const query = useInfiniteQuery({
    queryKey: collectionKeys.infinite(sort),
    initialPageParam: 0,
    queryFn: ({ pageParam }) => listCollections({ page: pageParam, size: DEFAULT_COLLECTION_PAGE_SIZE, sort }),
    getNextPageParam: (lastPage) => (lastPage.page + 1 < lastPage.totalPages ? lastPage.page + 1 : undefined),
    staleTime: 30_000,
  })

  const collections: CollectionResponse[] = query.data?.pages.flatMap((page) => page.content) ?? []
  const totalElements = query.data?.pages[0]?.totalElements ?? 0

  return {
    ...query,
    collections,
    totalElements,
  }
}

export function useCreateCollection() {
  const queryClient = useQueryClient()
  return useMutation({
    mutationFn: (payload: CreateCollectionPayload) => createCollection(payload),
    onSuccess: () => {
      void queryClient.invalidateQueries({ queryKey: collectionKeys.all })
    },
  })
}

export function useUpdateCollection() {
  const queryClient = useQueryClient()
  return useMutation({
    mutationFn: ({ id, payload }: { id: string; payload: UpdateCollectionPayload }) => updateCollection(id, payload),
    onSuccess: () => {
      void queryClient.invalidateQueries({ queryKey: collectionKeys.all })
      void queryClient.invalidateQueries({ queryKey: documentKeys.all })
    },
  })
}

export function useDeleteCollection() {
  const queryClient = useQueryClient()
  return useMutation({
    mutationFn: (id: string) => deleteCollection(id),
    onSuccess: () => {
      void queryClient.invalidateQueries({ queryKey: collectionKeys.all })
      void queryClient.invalidateQueries({ queryKey: documentKeys.all })
    },
  })
}

