import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { afterEach, describe, expect, it, vi } from 'vitest'
import {
  ACCOUNT_UNAVAILABLE_CODE,
  api,
  configureAuthInterceptors,
  getAccessToken,
  runSingleFlightRefresh,
  setAccessToken,
} from '@/lib/api'
import { AuthProvider } from './AuthContext'
import { LoginPage } from './LoginPage'
import { ProtectedRoute } from './ProtectedRoute'
import { RegisterPage } from './RegisterPage'

const USER = {
  id: '00000000-0000-0000-0000-000000000001',
  email: 'alice@example.com',
  displayName: 'Alice Smith',
  role: 'USER' as const,
  status: 'ACTIVE' as const,
  createdAt: '2026-12-29T10:00:00Z',
}

function renderWithAuth(initialEntries: Array<string | { pathname: string; state?: unknown }>, skipInitialRefresh = true) {
  return render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <MemoryRouter initialEntries={initialEntries}>
        <AuthProvider skipInitialRefresh={skipInitialRefresh}>
          <Routes>
            <Route path="/login" element={<LoginPage />} />
            <Route path="/register" element={<RegisterPage />} />
            <Route
              path="/"
              element={
                <ProtectedRoute>
                  <div>Protected Workspace</div>
                </ProtectedRoute>
              }
            />
          </Routes>
        </AuthProvider>
      </MemoryRouter>
    </QueryClientProvider>,
  )
}

afterEach(() => {
  cleanup()
  vi.restoreAllMocks()
  setAccessToken(null)
  localStorage.clear()
  sessionStorage.clear()
  document.cookie = 'XSRF-TOKEN=; Max-Age=0; path=/'
})

describe('Authentication UI', () => {
  it('validates login form and toggles password visibility', async () => {
    renderWithAuth(['/login'])

    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }))
    expect(await screen.findByText('Email is required.')).toBeTruthy()
    expect(screen.getByText('Password is required.')).toBeTruthy()

    const passwordInput = screen.getByLabelText('Password') as HTMLInputElement
    expect(passwordInput.type).toBe('password')
    fireEvent.click(screen.getByRole('button', { name: 'Show password' }))
    expect(passwordInput.type).toBe('text')
    fireEvent.click(screen.getByRole('button', { name: 'Hide password' }))
    expect(passwordInput.type).toBe('password')
  })

  it('logs in, keeps token strictly in memory, and navigates to protected workspace', async () => {
    vi.spyOn(api, 'post').mockResolvedValue({
      data: { accessToken: 'in-memory-jwt', tokenType: 'Bearer', expiresIn: 900, user: USER },
    })

    renderWithAuth([{ pathname: '/login', state: { from: { pathname: '//evil.example.com' } } }])
    fireEvent.change(screen.getByLabelText('Email'), { target: { value: 'alice@example.com' } })
    fireEvent.change(screen.getByLabelText('Password'), { target: { value: 'StrongPass123!' } })
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }))

    // Unsafe external redirect target is ignored and falls back to '/'
    expect(await screen.findByText('Protected Workspace')).toBeTruthy()
    expect(getAccessToken()).toBe('in-memory-jwt')
    expect(localStorage.length).toBe(0)
    expect(sessionStorage.length).toBe(0)
  })

  it('shows server problem+json error on invalid login', async () => {
    vi.spyOn(api, 'post').mockRejectedValue({
      isAxiosError: true,
      response: { status: 401, data: { detail: 'Invalid email or password.' } },
    })

    renderWithAuth(['/login'])
    fireEvent.change(screen.getByLabelText('Email'), { target: { value: 'alice@example.com' } })
    fireEvent.change(screen.getByLabelText('Password'), { target: { value: 'WrongPassword!' } })
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }))

    expect(await screen.findByRole('alert')).toBeTruthy()
    expect(screen.getByText('Invalid email or password.')).toBeTruthy()
    expect(getAccessToken()).toBeNull()
  })

  it('validates registration password length and confirmation match', async () => {
    renderWithAuth(['/register'])

    fireEvent.change(screen.getByLabelText('Full name'), { target: { value: 'Alice' } })
    fireEvent.change(screen.getByLabelText('Email'), { target: { value: 'alice@example.com' } })
    fireEvent.change(screen.getByLabelText('Password'), { target: { value: 'short' } })
    fireEvent.change(screen.getByLabelText('Confirm password'), { target: { value: 'different' } })
    fireEvent.click(screen.getByRole('button', { name: 'Create account' }))

    expect(await screen.findByText('Password must be at least 8 characters.')).toBeTruthy()
    expect(screen.getByText('Passwords do not match.')).toBeTruthy()
  })

  it('displays duplicate email error on registration', async () => {
    vi.spyOn(api, 'post').mockRejectedValue({
      isAxiosError: true,
      response: { status: 409, data: { detail: 'An account with this email already exists.' } },
    })

    renderWithAuth(['/register'])
    fireEvent.change(screen.getByLabelText('Full name'), { target: { value: 'Alice' } })
    fireEvent.change(screen.getByLabelText('Email'), { target: { value: 'alice@example.com' } })
    fireEvent.change(screen.getByLabelText('Password'), { target: { value: 'StrongPass123!' } })
    fireEvent.change(screen.getByLabelText('Confirm password'), { target: { value: 'StrongPass123!' } })
    fireEvent.click(screen.getByRole('button', { name: 'Create account' }))

    expect(await screen.findByText('An account with this email already exists.')).toBeTruthy()
  })

  it('bootstraps CSRF via /auth/csrf and redirects to login when silent session restore fails', async () => {
    const getSpy = vi.spyOn(api, 'get').mockResolvedValue({ status: 204, data: null })
    const postSpy = vi.spyOn(api, 'post').mockRejectedValue({
      isAxiosError: true,
      response: { status: 401, data: { detail: 'Refresh token is missing.' } },
    })

    renderWithAuth(['/'], false)

    await waitFor(() => {
      expect(screen.getByRole('heading', { name: 'Sign in' })).toBeTruthy()
    })
    expect(getSpy).toHaveBeenCalledWith('/auth/csrf')
    expect(postSpy).toHaveBeenCalledWith('/auth/refresh')
    expect(getAccessToken()).toBeNull()
    expect(localStorage.length).toBe(0)
    expect(sessionStorage.length).toBe(0)
  })

  it('deduplicates concurrent refresh calls into a single in-flight request', async () => {
    const runner = vi.fn(async () => {
      await new Promise((resolve) => setTimeout(resolve, 20))
      return 'refreshed-jwt'
    })

    const [a, b, c] = await Promise.all([
      runSingleFlightRefresh(runner),
      runSingleFlightRefresh(runner),
      runSingleFlightRefresh(runner),
    ])

    expect(runner).toHaveBeenCalledTimes(1)
    expect(a).toBe('refreshed-jwt')
    expect(b).toBe('refreshed-jwt')
    expect(c).toBe('refreshed-jwt')
  })

  it('clears session on 403 ACCOUNT_UNAVAILABLE but not on ordinary 403 errors', async () => {
    const onRefresh = vi.fn(async () => 'should-not-run')
    const onAuthFailure = vi.fn()
    configureAuthInterceptors({ onRefresh, onAuthFailure })

    // Ordinary permission 403 must NOT log the user out.
    const ordinary403 = {
      config: { url: '/users/me', headers: {} },
      response: { status: 403, data: { title: 'Forbidden', detail: 'Insufficient role.' } },
    }
    const responseReject = (api.interceptors.response as unknown as {
      handlers: Array<{ rejected: (err: unknown) => Promise<unknown> }>
    }).handlers[0].rejected

    await expect(responseReject(ordinary403)).rejects.toBe(ordinary403)
    expect(onAuthFailure).not.toHaveBeenCalled()
    expect(onRefresh).not.toHaveBeenCalled()

    // Explicit ACCOUNT_UNAVAILABLE 403 must clear session without triggering refresh.
    const disabled403 = {
      config: { url: '/users/me', headers: {} },
      response: {
        status: 403,
        data: { title: 'Account unavailable', code: ACCOUNT_UNAVAILABLE_CODE, detail: 'Account is disabled or locked.' },
      },
    }
    await expect(responseReject(disabled403)).rejects.toBe(disabled403)
    expect(onAuthFailure).toHaveBeenCalledTimes(1)
    expect(onRefresh).not.toHaveBeenCalled()
  })

  it('redirects unauthenticated users from protected route to login', async () => {
    renderWithAuth(['/'])
    await waitFor(() => {
      expect(screen.getByRole('heading', { name: 'Sign in' })).toBeTruthy()
    })
  })
})
