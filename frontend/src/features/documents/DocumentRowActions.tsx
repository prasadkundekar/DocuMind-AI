import { Download, FolderInput, Info, Loader2, Trash2 } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { cn } from '@/lib/utils'
import type { DocumentResponse } from './documentsApi'

export interface DocumentRowActionsProps {
  document: DocumentResponse
  isDownloading: boolean
  touchFriendly?: boolean
  onDownload: (doc: DocumentResponse) => void
  onAssign: (doc: DocumentResponse) => void
  onDetails: (doc: DocumentResponse) => void
  onDelete: (doc: DocumentResponse) => void
}

export function DocumentRowActions({
  document,
  isDownloading,
  touchFriendly = false,
  onDownload,
  onAssign,
  onDetails,
  onDelete,
}: DocumentRowActionsProps) {
  const btnSize = touchFriendly ? 'h-9 w-9' : 'h-8 w-8'
  return (
    <div className={cn('flex items-center justify-end', touchFriendly ? 'gap-2' : 'gap-0.5')}>
      <Button
        variant="ghost"
        size="icon"
        className={btnSize}
        onClick={() => onDownload(document)}
        disabled={isDownloading}
        aria-label={`Download ${document.filename}`}
        title="Download"
      >
        {isDownloading ? (
          <Loader2 className="h-4 w-4 animate-spin" aria-hidden="true" />
        ) : (
          <Download className="h-4 w-4" aria-hidden="true" />
        )}
      </Button>
      <Button
        variant="ghost"
        size="icon"
        className={btnSize}
        onClick={() => onAssign(document)}
        aria-label={`Assign collection for ${document.filename}`}
        title="Assign collection"
      >
        <FolderInput className="h-4 w-4" aria-hidden="true" />
      </Button>
      <Button
        variant="ghost"
        size="icon"
        className={btnSize}
        onClick={() => onDetails(document)}
        aria-label={`View details for ${document.filename}`}
        title="Details"
      >
        <Info className="h-4 w-4" aria-hidden="true" />
      </Button>
      <Button
        variant="ghost"
        size="icon"
        className={cn(btnSize, 'text-muted hover:text-down')}
        onClick={() => onDelete(document)}
        aria-label={`Delete ${document.filename}`}
        title="Delete"
      >
        <Trash2 className="h-4 w-4" aria-hidden="true" />
      </Button>
    </div>
  )
}
