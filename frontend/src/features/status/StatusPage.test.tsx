import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { cleanup, render, screen } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { api } from '@/lib/api'
import { StatusPage } from './StatusPage'

const renderPage = () =>
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <StatusPage />
    </QueryClientProvider>,
  )

afterEach(() => {
  cleanup()
  vi.restoreAllMocks()
})

describe('StatusPage', () => {
  it('shows a degraded system when the AI service is down', async () => {
    vi.spyOn(api, 'get').mockResolvedValue({
      data: { status: 'DEGRADED', components: { backend: 'UP', database: 'UP', aiService: 'DOWN' } },
    })
    renderPage()

    expect(await screen.findByText(/AI features are unavailable/)).toBeTruthy()
    expect(screen.getAllByText('Running')).toHaveLength(2)
    expect(screen.getAllByText('Unavailable')).toHaveLength(1)
  })

  it('explains what to do when the API is unreachable', async () => {
    vi.spyOn(api, 'get').mockRejectedValue(new Error('network'))
    renderPage()

    expect(await screen.findByText(/Check that the backend is running/)).toBeTruthy()
    expect(screen.getAllByText('Unknown')).toHaveLength(2)
  })
})
