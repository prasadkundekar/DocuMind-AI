import { describe, expect, it } from 'vitest'
import { formatDocumentDate, formatFileSize, getMediaTypeLabel, getStatusMeta } from './documentFormat'
import {
  codePointLength,
  isValidUuid,
  MAX_FILE_BYTES,
  parseDocumentListSearchParams,
  validateCollectionDescription,
  validateCollectionName,
  validateDocumentFilename,
  validateUploadFile,
} from './documentValidation'

describe('documentValidation', () => {
  it('counts Unicode code points accurately for supplementary characters', () => {
    const emoji = '😀'.repeat(255)
    expect(emoji.length).toBe(510)
    expect(codePointLength(emoji)).toBe(255)
    expect(validateDocumentFilename(`${'😀'.repeat(251)}.pdf`)).toBeNull()
    expect(validateDocumentFilename(`${'😀'.repeat(252)}.pdf`)).toBe('Filename must be at most 255 characters.')
  })

  it('accepts valid PDF, DOCX, TXT and Unicode filenames and rejects disallowed ones', () => {
    expect(validateDocumentFilename('report.pdf')).toBeNull()
    expect(validateDocumentFilename('spec.DOCX')).toBeNull()
    expect(validateDocumentFilename('résumé notes.txt')).toBeNull()

    expect(validateDocumentFilename('   ')).toBe('Filename is required.')
    expect(validateDocumentFilename('.')).toBe('Filename is invalid.')
    expect(validateDocumentFilename('..')).toBe('Filename is invalid.')
    expect(validateDocumentFilename('../evil.pdf')).toBe('Filename contains disallowed characters.')
    expect(validateDocumentFilename('dir\\file.pdf')).toBe('Filename contains disallowed characters.')
    expect(validateDocumentFilename('bad"name.pdf')).toBe('Filename contains disallowed characters.')
    expect(validateDocumentFilename('null\0name.pdf')).toBe('Filename contains disallowed characters.')
    expect(validateDocumentFilename('ctrl\nname.pdf')).toBe('Filename contains disallowed characters.')
    expect(validateDocumentFilename('spoof\u202Efdp.txt')).toBe('Filename contains disallowed characters.')
    expect(validateDocumentFilename('iso\u2066name.pdf')).toBe('Filename contains disallowed characters.')
    expect(validateDocumentFilename('rlm\u200Fname.pdf')).toBe('Filename contains disallowed characters.')
    expect(validateDocumentFilename('program.exe')).toBe('Only PDF, DOCX, and TXT files are supported.')
    expect(validateDocumentFilename('noextension')).toBe('Only PDF, DOCX, and TXT files are supported.')
    expect(validateDocumentFilename('.hidden')).toBe('Only PDF, DOCX, and TXT files are supported.')
  })

  it('enforces exact 25 MiB and non-empty file size boundaries', () => {
    const empty = new File([], 'empty.txt', { type: 'text/plain' })
    expect(validateUploadFile(empty)).toBe('File must not be empty.')

    const exact = new File(['a'], 'exact.pdf', { type: 'application/pdf' })
    Object.defineProperty(exact, 'size', { value: MAX_FILE_BYTES })
    expect(validateUploadFile(exact)).toBeNull()

    const over = new File(['a'], 'over.pdf', { type: 'application/pdf' })
    Object.defineProperty(over, 'size', { value: MAX_FILE_BYTES + 1 })
    expect(validateUploadFile(over)).toBe('File exceeds the maximum allowed size of 25 MiB.')
  })

  it('validates collection names, descriptions, and UUIDs in code points', () => {
    expect(validateCollectionName('Contracts')).toBeNull()
    expect(validateCollectionName('   ')).toBe('Collection name is required.')
    expect(validateCollectionName('😀'.repeat(100))).toBeNull()
    expect(validateCollectionName('😀'.repeat(101))).toBe('Collection name must be at most 100 characters.')

    expect(validateCollectionDescription('')).toBeNull()
    expect(validateCollectionDescription('😀'.repeat(500))).toBeNull()
    expect(validateCollectionDescription('😀'.repeat(501))).toBe('Description must be at most 500 characters.')

    expect(isValidUuid('00000000-0000-4000-8000-000000000001')).toBe(true)
    expect(isValidUuid('not-a-uuid')).toBe(false)
    expect(isValidUuid(null)).toBe(false)
  })

  it('safely parses malformed URL search params without emitting conflicting filters', () => {
    const parsed = parseDocumentListSearchParams(
      new URLSearchParams({
        scope: 'bad-id',
        q: 'x'.repeat(256),
        status: 'HACKED',
        mediaType: 'text/html',
        sort: 'storageKey,asc',
        page: '-3',
        size: '500',
      }),
    )

    expect(parsed.scope).toBe('all')
    expect(parsed.q).toBe('')
    expect(parsed.status).toBeUndefined()
    expect(parsed.mediaType).toBeUndefined()
    expect(parsed.sort).toBe('createdAt,desc')
    expect(parsed.page).toBe(0)
    expect(parsed.size).toBe(20)
    expect(parsed.warnings.length).toBeGreaterThanOrEqual(6)

    const validCol = '11111111-1111-4111-8111-111111111111'
    const valid = parseDocumentListSearchParams(
      new URLSearchParams({
        scope: validCol,
        q: 'quarterly',
        status: 'uploaded',
        mediaType: 'application/pdf',
        sort: 'filename,asc',
        page: '2',
        size: '50',
      }),
    )
    expect(valid).toEqual({
      scope: validCol,
      q: 'quarterly',
      status: 'UPLOADED',
      mediaType: 'application/pdf',
      sort: 'filename,asc',
      page: 2,
      size: 50,
      warnings: [],
    })
  })
})

describe('documentFormat', () => {
  it('formats sizes, media types, dates, and honest UPLOADED status copy', () => {
    expect(formatFileSize(512)).toBe('512 B')
    expect(formatFileSize(2048)).toBe('2.0 KiB')
    expect(formatFileSize(26_214_400)).toBe('25.0 MiB')
    expect(getMediaTypeLabel('application/pdf')).toBe('PDF')
    expect(getMediaTypeLabel('application/vnd.openxmlformats-officedocument.wordprocessingml.document')).toBe('DOCX')
    expect(getMediaTypeLabel('text/plain')).toBe('TXT')
    expect(formatDocumentDate('invalid-date')).toBe('—')

    const uploadedMeta = getStatusMeta('UPLOADED')
    expect(uploadedMeta.label).toBe('Uploaded')
    expect(uploadedMeta.description).toContain('not available yet')
  })
})

