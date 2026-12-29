import type { DocumentStatus, SupportedMediaType } from './documentValidation'

export interface DocumentStatusMeta {
  label: string
  variant: 'neutral' | 'primary' | 'up' | 'down' | 'warning'
  description: string
}

const STATUS_META: Record<DocumentStatus, DocumentStatusMeta> = {
  UPLOADED: {
    label: 'Uploaded',
    variant: 'neutral',
    description: 'Stored securely. Text extraction and AI indexing are not available yet.',
  },
  PROCESSING: {
    label: 'Processing',
    variant: 'primary',
    description: 'Document processing is in progress.',
  },
  READY: {
    label: 'Ready',
    variant: 'up',
    description: 'Document is ready.',
  },
  FAILED: {
    label: 'Failed',
    variant: 'down',
    description: 'Document processing failed.',
  },
}

const MEDIA_TYPE_LABELS: Record<SupportedMediaType, string> = {
  'application/pdf': 'PDF',
  'application/vnd.openxmlformats-officedocument.wordprocessingml.document': 'DOCX',
  'text/plain': 'TXT',
}

export function getStatusMeta(status: DocumentStatus): DocumentStatusMeta {
  return STATUS_META[status] ?? STATUS_META.UPLOADED
}

export function getMediaTypeLabel(mediaType: SupportedMediaType): string {
  return MEDIA_TYPE_LABELS[mediaType] ?? mediaType
}

/** Formats byte sizes using binary units (KiB/MiB) matching backend 25 MiB enforcement. */
export function formatFileSize(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes < 0) {
    return '—'
  }
  if (bytes < 1024) {
    return `${bytes} B`
  }
  const kib = bytes / 1024
  if (kib < 1024) {
    return `${kib < 10 ? kib.toFixed(1) : Math.round(kib)} KiB`
  }
  const mib = kib / 1024
  return `${mib < 10 ? mib.toFixed(1) : mib.toFixed(1)} MiB`
}

export function formatDocumentDate(isoTimestamp: string): string {
  if (!isoTimestamp) {
    return '—'
  }
  const date = new Date(isoTimestamp)
  if (Number.isNaN(date.getTime())) {
    return '—'
  }
  return date.toLocaleDateString(undefined, {
    year: 'numeric',
    month: 'short',
    day: 'numeric',
  })
}

export function formatDocumentDateTime(isoTimestamp: string): string {
  if (!isoTimestamp) {
    return '—'
  }
  const date = new Date(isoTimestamp)
  if (Number.isNaN(date.getTime())) {
    return '—'
  }
  return date.toLocaleString(undefined, {
    year: 'numeric',
    month: 'short',
    day: 'numeric',
    hour: '2-digit',
    minute: '2-digit',
  })
}

