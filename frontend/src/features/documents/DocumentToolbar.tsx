import { Folder, Search, Upload, X } from 'lucide-react'
import { useId } from 'react'
import { Button } from '@/components/ui/button'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Select } from '@/components/ui/select'
import {
  codePointLength,
  MAX_SEARCH_CODE_POINTS,
  type DocumentSort,
  type DocumentStatus,
  type SupportedMediaType,
} from './documentValidation'

export interface DocumentToolbarProps {
  searchInput: string
  searchError?: string | null
  status?: DocumentStatus
  mediaType?: SupportedMediaType
  sort: DocumentSort
  hasActiveFilters: boolean
  activeScopeLabel: string
  onSearchChange: (value: string) => void
  onStatusChange: (status: DocumentStatus | undefined) => void
  onMediaTypeChange: (mediaType: SupportedMediaType | undefined) => void
  onSortChange: (sort: DocumentSort) => void
  onClearFilters: () => void
  onOpenCollectionsDrawer: () => void
  onOpenUpload: () => void
}

export function DocumentToolbar({
  searchInput,
  searchError,
  status,
  mediaType,
  sort,
  hasActiveFilters,
  activeScopeLabel,
  onSearchChange,
  onStatusChange,
  onMediaTypeChange,
  onSortChange,
  onClearFilters,
  onOpenCollectionsDrawer,
  onOpenUpload,
}: DocumentToolbarProps) {
  const searchId = useId()
  const searchErrorId = useId()
  const statusId = useId()
  const typeId = useId()
  const sortId = useId()

  const searchLength = codePointLength(searchInput.trim())
  const showSearchCounter = searchLength > MAX_SEARCH_CODE_POINTS - 30

  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex min-w-0 items-center gap-2">
          <Button
            variant="outline"
            size="sm"
            className="lg:hidden"
            onClick={onOpenCollectionsDrawer}
            aria-label="Open collections filter"
          >
            <Folder className="h-4 w-4" aria-hidden="true" />
            <span>Collections</span>
          </Button>
          <h1 className="truncate text-xl font-semibold tracking-tight text-foreground sm:text-2xl">
            {activeScopeLabel}
          </h1>
        </div>

        <Button onClick={onOpenUpload}>
          <Upload className="h-4 w-4" aria-hidden="true" />
          <span>Upload documents</span>
        </Button>
      </div>

      <div className="grid gap-3 sm:grid-cols-2 xl:grid-cols-[minmax(0,1fr)_160px_140px_175px]">
        <div className="space-y-1 sm:col-span-2 xl:col-span-1">
          <div className="relative">
            <Label htmlFor={searchId} className="sr-only">
              Search documents
            </Label>
            <Search
              className="pointer-events-none absolute top-1/2 left-3 h-4 w-4 -translate-y-1/2 text-muted"
              aria-hidden="true"
            />
            <Input
              id={searchId}
              type="search"
              value={searchInput}
              onChange={(event) => onSearchChange(event.target.value)}
              placeholder="Search by filename…"
              className="pl-9 pr-9"
              aria-invalid={searchError ? 'true' : undefined}
              aria-describedby={searchError ? searchErrorId : undefined}
            />
            {searchInput ? (
              <button
                type="button"
                onClick={() => onSearchChange('')}
                aria-label="Clear search"
                className="absolute top-1/2 right-2.5 -translate-y-1/2 cursor-pointer rounded p-1 text-muted hover:text-foreground focus-visible:outline-2 focus-visible:outline-primary"
              >
                <X className="h-3.5 w-3.5" aria-hidden="true" />
              </button>
            ) : null}
          </div>
          {searchError || showSearchCounter ? (
            <div className="flex items-center justify-between gap-2 text-xs">
              {searchError ? (
                <p id={searchErrorId} role="alert" className="text-down">
                  {searchError}
                </p>
              ) : (
                <span />
              )}
              <span className={searchError ? 'text-down' : 'text-muted'}>
                {searchLength}/{MAX_SEARCH_CODE_POINTS}
              </span>
            </div>
          ) : null}
        </div>

        <div>
          <Label htmlFor={statusId} className="sr-only">
            Filter by status
          </Label>
          <Select
            id={statusId}
            value={status ?? ''}
            onChange={(event) =>
              onStatusChange((event.target.value || undefined) as DocumentStatus | undefined)
            }
          >
            <option value="">All statuses</option>
            <option value="UPLOADED">Uploaded</option>
            <option value="PROCESSING">Processing</option>
            <option value="READY">Ready</option>
            <option value="FAILED">Failed</option>
          </Select>
        </div>

        <div>
          <Label htmlFor={typeId} className="sr-only">
            Filter by file type
          </Label>
          <Select
            id={typeId}
            value={mediaType ?? ''}
            onChange={(event) =>
              onMediaTypeChange((event.target.value || undefined) as SupportedMediaType | undefined)
            }
          >
            <option value="">All types</option>
            <option value="application/pdf">PDF</option>
            <option value="application/vnd.openxmlformats-officedocument.wordprocessingml.document">DOCX</option>
            <option value="text/plain">TXT</option>
          </Select>
        </div>

        <div>
          <Label htmlFor={sortId} className="sr-only">
            Sort documents
          </Label>
          <Select
            id={sortId}
            value={sort}
            onChange={(event) => onSortChange(event.target.value as DocumentSort)}
          >
            <option value="createdAt,desc">Newest first</option>
            <option value="createdAt,asc">Oldest first</option>
            <option value="filename,asc">Filename (A–Z)</option>
            <option value="filename,desc">Filename (Z–A)</option>
            <option value="sizeBytes,desc">Largest first</option>
            <option value="sizeBytes,asc">Smallest first</option>
            <option value="status,asc">Status (A–Z)</option>
            <option value="status,desc">Status (Z–A)</option>
          </Select>
        </div>
      </div>

      {hasActiveFilters ? (
        <div className="flex items-center justify-end">
          <Button variant="ghost" size="sm" onClick={onClearFilters}>
            <X className="h-3.5 w-3.5" aria-hidden="true" />
            <span>Clear filters</span>
          </Button>
        </div>
      ) : null}
    </div>
  )
}
