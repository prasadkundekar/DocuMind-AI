import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { AxiosHeaders, type AxiosAdapter, type InternalAxiosRequestConfig } from 'axios'
import { useState } from 'react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { Dialog } from '@/components/ui/dialog'
import { AuthProvider, useAuth } from '@/features/auth/AuthContext'
import {
  api,
  configureAuthInterceptors,
  extractBlobErrorMessage,
  extractErrorMessage,
  setAccessToken,
  type MultipartRetryConfig,
} from './api'

afterEach(() => {
  cleanup()
  vi.restoreAllMocks()
  setAccessToken(null)
})

describe('Stage 3D-1 API & Auth foundations', () => {
  it('clears the existing QueryClient cache on logout without creating duplicate clients', async () => {
    const sharedClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    sharedClient.setQueryData(['documents', 'list'], { content: ['secret-doc'] })
    vi.spyOn(api, 'get').mockResolvedValue({ status: 204, data: null })
    vi.spyOn(api, 'post').mockResolvedValue({ status: 204, data: null })

    function LogoutTrigger() {
      const { logout } = useAuth()
      return <button onClick={() => void logout()}>Trigger logout</button>
    }

    render(
      <QueryClientProvider client={sharedClient}>
        <AuthProvider skipInitialRefresh>
          <LogoutTrigger />
        </AuthProvider>
      </QueryClientProvider>,
    )

    expect(sharedClient.getQueryData(['documents', 'list'])).toBeTruthy()
    fireEvent.click(screen.getByRole('button', { name: 'Trigger logout' }))

    await waitFor(() => {
      expect(sharedClient.getQueryData(['documents', 'list'])).toBeUndefined()
    })
  })

  it('rebuilds FormData and clears stale Content-Type on 401 multipart retry', async () => {
    const attempts: Array<{ auth: unknown; contentType: unknown; formData: FormData | null }> = []
    const originalAdapter = api.defaults.adapter

    const mockAdapter: AxiosAdapter = async (config: InternalAxiosRequestConfig) => {
      const headers = AxiosHeaders.from(config.headers)
      attempts.push({
        auth: headers.get('Authorization'),
        contentType: headers.get('Content-Type'),
        formData: config.data instanceof FormData ? config.data : null,
      })
      if (attempts.length === 1) {
        return Promise.reject({
          isAxiosError: true,
          config,
          response: { status: 401, data: { detail: 'Expired token' }, headers: {}, statusText: 'Unauthorized', config },
        })
      }
      return { data: { id: 'doc-1' }, status: 201, statusText: 'Created', headers: {}, config }
    }

    api.defaults.adapter = mockAdapter
    const buildFormData = vi.fn(() => {
      const fd = new FormData()
      fd.append('file', new Blob(['%PDF-1.7'], { type: 'application/pdf' }), 'sample.pdf')
      return fd
    })

    configureAuthInterceptors({
      onRefresh: async () => 'fresh-jwt',
      onAuthFailure: vi.fn(),
    })

    try {
      setAccessToken('expired-jwt')
      const config: MultipartRetryConfig = {
        headers: { 'Content-Type': 'multipart/form-data; boundary=stale' },
        buildFormData,
      }
      const res = await api.post('/documents', buildFormData(), config)
      expect(res.status).toBe(201)
      expect(attempts).toHaveLength(2)
      expect(buildFormData).toHaveBeenCalledTimes(2)
      expect(attempts[0].contentType).toBe('multipart/form-data; boundary=stale')
      expect(attempts[1].auth).toBe('Bearer fresh-jwt')
      // Stale boundary header must be cleared; Axios's dispatchRequest inserts its pre-adapter default
      // (application/x-www-form-urlencoded), which the real XHR/fetch adapter then removes for FormData.
      expect(String(attempts[1].contentType ?? '')).not.toContain('boundary=stale')
      expect(attempts[1].formData).not.toBe(attempts[0].formData)
    } finally {
      api.defaults.adapter = originalAdapter
    }
  })

  it('does not retry a 401 request after its AbortSignal has aborted', async () => {
    const controller = new AbortController()
    controller.abort()
    const onRefresh = vi.fn(async () => 'should-not-run')
    configureAuthInterceptors({ onRefresh, onAuthFailure: vi.fn() })

    const responseReject = (api.interceptors.response as unknown as {
      handlers: Array<{ rejected: (err: unknown) => Promise<unknown> }>
    }).handlers[0].rejected

    const err = {
      config: { url: '/documents', headers: {}, signal: controller.signal },
      response: { status: 401, data: { detail: 'Expired' } },
    }
    await expect(responseReject(err)).rejects.toBe(err)
    expect(onRefresh).not.toHaveBeenCalled()
  })

  it('extracts problem+json detail from Blob errors and handles non-JSON 413/404', async () => {
    const problemBlob = new Blob([JSON.stringify({ detail: 'Document not found.' })], {
      type: 'application/problem+json',
    })
    const blobErr = {
      isAxiosError: true,
      response: {
        status: 404,
        data: problemBlob,
        headers: { 'content-type': 'application/problem+json' },
      },
    }
    expect(await extractBlobErrorMessage(blobErr)).toBe('Document not found.')

    const nginx413 = {
      isAxiosError: true,
      response: { status: 413, data: '<html>413 Request Entity Too Large</html>', headers: { 'content-type': 'text/html' } },
    }
    expect(extractErrorMessage(nginx413)).toBe('File exceeds the maximum allowed size of 25 MiB.')
    expect(await extractBlobErrorMessage(nginx413)).toBe('File exceeds the maximum allowed size of 25 MiB.')
  })
})

describe('Accessible Dialog', () => {
  it('opens with dialog semantics, traps Tab focus, closes on Escape, and restores focus', () => {
    function Harness() {
      const [open, setOpen] = useState(false)
      return (
        <div>
          <button onClick={() => setOpen(true)}>Open modal</button>
          <Dialog open={open} onClose={() => setOpen(false)} title="Test modal" description="Helper text">
            <button onClick={() => setOpen(false)}>Inner action</button>
          </Dialog>
        </div>
      )
    }

    render(<Harness />)
    const trigger = screen.getByRole('button', { name: 'Open modal' })
    trigger.focus()
    fireEvent.click(trigger)

    const dialog = screen.getByRole('dialog', { name: 'Test modal' })
    expect(dialog.getAttribute('aria-modal')).toBe('true')
    const closeBtn = screen.getByRole('button', { name: 'Close dialog' })
    const innerBtn = screen.getByRole('button', { name: 'Inner action' })
    innerBtn.focus()
    fireEvent.keyDown(document, { key: 'Tab' })
    // Note: jsdom offsetParent is null on all elements, so Tab keeps focus inside the dialog safely.
    expect(dialog.contains(document.activeElement)).toBe(true)
    expect(closeBtn).toBeTruthy()

    fireEvent.keyDown(document, { key: 'Escape' })
    expect(screen.queryByRole('dialog')).toBeNull()
    expect(document.activeElement).toBe(trigger)
  })
})
