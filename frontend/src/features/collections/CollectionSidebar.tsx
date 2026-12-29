import { Folder, FolderPlus, Inbox, Layers, Loader2, Pencil, Trash2 } from 'lucide-react'
import { Alert } from '@/components/ui/alert'
import { Badge } from '@/components/ui/badge'
import { Button } from '@/components/ui/button'
import { cn } from '@/lib/utils'
import type { DocumentScope } from '@/features/documents/documentValidation'
import type { CollectionResponse } from './collectionsApi'

export interface CollectionSidebarProps {
  collections: CollectionResponse[]
  totalElements: number
  isLoading: boolean
  isError: boolean
  errorMessage?: string
  hasNextPage: boolean
  isFetchingNextPage: boolean
  activeScope: DocumentScope
  onSelectScope: (scope: DocumentScope) => void
  onCreate: () => void
  onEdit: (collection: CollectionResponse) => void
  onDelete: (collection: CollectionResponse) => void
  onLoadMore: () => void
  onRetry: () => void
}

function scopeItemClass(active: boolean): string {
  return cn(
    'flex w-full cursor-pointer items-center justify-between gap-2 rounded-lg px-3 py-2 text-left text-sm transition-colors focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-primary',
    active
      ? 'bg-primary/10 font-medium text-primary'
      : 'text-foreground hover:bg-background',
  )
}

export function CollectionSidebar({
  collections,
  totalElements,
  isLoading,
  isError,
  errorMessage,
  hasNextPage,
  isFetchingNextPage,
  activeScope,
  onSelectScope,
  onCreate,
  onEdit,
  onDelete,
  onLoadMore,
  onRetry,
}: CollectionSidebarProps) {
  return (
    <aside aria-label="Collections" className="flex flex-col gap-4">
      <div className="flex items-center justify-between gap-2">
        <h2 className="text-sm font-semibold tracking-tight text-foreground">Collections</h2>
        <Button variant="outline" size="sm" onClick={onCreate}>
          <FolderPlus className="h-3.5 w-3.5" aria-hidden="true" />
          <span>New</span>
        </Button>
      </div>

      <nav aria-label="Document scopes" className="space-y-1">
        <button
          type="button"
          className={scopeItemClass(activeScope === 'all')}
          aria-current={activeScope === 'all' ? 'true' : undefined}
          onClick={() => onSelectScope('all')}
        >
          <span className="flex min-w-0 items-center gap-2">
            <Layers className="h-4 w-4 shrink-0" aria-hidden="true" />
            <span className="truncate">All documents</span>
          </span>
        </button>

        <button
          type="button"
          className={scopeItemClass(activeScope === 'unassigned')}
          aria-current={activeScope === 'unassigned' ? 'true' : undefined}
          onClick={() => onSelectScope('unassigned')}
        >
          <span className="flex min-w-0 items-center gap-2">
            <Inbox className="h-4 w-4 shrink-0" aria-hidden="true" />
            <span className="truncate">Unassigned</span>
          </span>
        </button>
      </nav>

      <div className="border-t border-border pt-3">
        {isLoading ? (
          <div className="space-y-2" role="status" aria-live="polite" aria-label="Loading collections">
            <div className="h-9 animate-pulse rounded-lg bg-border/50" />
            <div className="h-9 animate-pulse rounded-lg bg-border/50" />
            <div className="h-9 animate-pulse rounded-lg bg-border/50" />
          </div>
        ) : isError ? (
          <div className="space-y-2">
            <Alert variant="error" className="text-xs">
              <span>{errorMessage || 'Failed to load collections.'}</span>
            </Alert>
            <Button variant="outline" size="sm" className="w-full" onClick={onRetry}>
              Retry collections
            </Button>
          </div>
        ) : collections.length === 0 ? (
          <div className="rounded-lg border border-dashed border-border px-3 py-4 text-center">
            <p className="text-xs text-muted">No collections yet.</p>
            <Button variant="ghost" size="sm" className="mt-2" onClick={onCreate}>
              Create your first collection
            </Button>
          </div>
        ) : (
          <div className="space-y-1">
            <ul className="space-y-1" aria-label="Your collections">
              {collections.map((collection) => {
                const isActive = activeScope === collection.id
                return (
                  <li key={collection.id} className="group flex items-center gap-1">
                    <button
                      type="button"
                      className={cn(scopeItemClass(isActive), 'min-w-0 flex-1 pr-2')}
                      aria-current={isActive ? 'true' : undefined}
                      aria-label={`${collection.name} (${collection.documentCount} document${collection.documentCount === 1 ? '' : 's'})`}
                      title={collection.description ? `${collection.name} — ${collection.description}` : collection.name}
                      onClick={() => onSelectScope(collection.id)}
                    >
                      <span className="flex min-w-0 items-center gap-2">
                        <Folder className="h-4 w-4 shrink-0" aria-hidden="true" />
                        <span className="truncate">{collection.name}</span>
                      </span>
                      <Badge variant={isActive ? 'primary' : 'neutral'} className="px-2 py-0 text-[11px]">
                        {collection.documentCount}
                      </Badge>
                    </button>

                    <div className="flex shrink-0 items-center gap-0.5">
                      <Button
                        variant="ghost"
                        size="icon"
                        className="h-7 w-7 text-muted hover:text-foreground"
                        aria-label={`Edit collection ${collection.name}`}
                        onClick={() => onEdit(collection)}
                      >
                        <Pencil className="h-3.5 w-3.5" aria-hidden="true" />
                      </Button>
                      <Button
                        variant="ghost"
                        size="icon"
                        className="h-7 w-7 text-muted hover:text-down"
                        aria-label={`Delete collection ${collection.name}`}
                        onClick={() => onDelete(collection)}
                      >
                        <Trash2 className="h-3.5 w-3.5" aria-hidden="true" />
                      </Button>
                    </div>
                  </li>
                )
              })}
            </ul>

            {hasNextPage ? (
              <Button
                variant="outline"
                size="sm"
                className="mt-2 w-full"
                onClick={onLoadMore}
                disabled={isFetchingNextPage}
              >
                {isFetchingNextPage ? (
                  <>
                    <Loader2 className="h-3.5 w-3.5 animate-spin" aria-hidden="true" />
                    <span>Loading…</span>
                  </>
                ) : (
                  <span>
                    Load more ({collections.length} of {totalElements})
                  </span>
                )}
              </Button>
            ) : null}
          </div>
        )}
      </div>
    </aside>
  )
}
