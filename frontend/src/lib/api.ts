import axios, { type AxiosError, type InternalAxiosRequestConfig } from 'axios'

export type State = 'UP' | 'DEGRADED' | 'DOWN'

export interface SystemStatus {
  status: State
  components: { backend: State; database: State; aiService: State }
}

export interface ProblemDetail {
  title?: string
  status?: number
  detail?: string
  code?: string
  errors?: Record<string, string>
}

interface RetryableConfig extends InternalAxiosRequestConfig {
  _retried?: boolean
}

export const ACCOUNT_UNAVAILABLE_CODE = 'ACCOUNT_UNAVAILABLE'

// Access token lives strictly in memory — never localStorage or sessionStorage.
let accessToken: string | null = null
let refreshHandler: (() => Promise<string | null>) | null = null
let authFailureHandler: (() => void) | null = null
let inflightRefresh: Promise<string | null> | null = null

export function setAccessToken(token: string | null): void {
  accessToken = token
}

export function getAccessToken(): string | null {
  return accessToken
}

export function configureAuthInterceptors(options: {
  onRefresh: () => Promise<string | null>
  onAuthFailure: () => void
}): void {
  refreshHandler = options.onRefresh
  authFailureHandler = options.onAuthFailure
}

/** Shares a single in-flight refresh promise across startup restoration and 401 retries. */
export function runSingleFlightRefresh(runner: () => Promise<string | null>): Promise<string | null> {
  if (!inflightRefresh) {
    inflightRefresh = runner().finally(() => {
      inflightRefresh = null
    })
  }
  return inflightRefresh
}

export function readCookie(name: string): string | null {
  if (typeof document === 'undefined' || !document.cookie) {
    return null
  }
  const encoded = encodeURIComponent(name) + '='
  for (const part of document.cookie.split(';')) {
    const trimmed = part.trim()
    if (trimmed.startsWith(encoded)) {
      return decodeURIComponent(trimmed.slice(encoded.length))
    }
  }
  return null
}

export const api = axios.create({
  baseURL: '/api/v1',
  timeout: 10_000,
  withCredentials: true,
  xsrfCookieName: 'XSRF-TOKEN',
  xsrfHeaderName: 'X-XSRF-TOKEN',
})

api.interceptors.request.use((config) => {
  if (accessToken && !config.headers.Authorization) {
    config.headers.Authorization = `Bearer ${accessToken}`
  }
  const xsrf = readCookie('XSRF-TOKEN')
  if (xsrf && config.method && ['post', 'put', 'patch', 'delete'].includes(config.method.toLowerCase())) {
    config.headers['X-XSRF-TOKEN'] = xsrf
  }
  return config
})

const AUTH_PATHS = ['/auth/login', '/auth/register', '/auth/refresh', '/auth/logout', '/auth/csrf']

api.interceptors.response.use(
  (response) => response,
  async (error: AxiosError<ProblemDetail>) => {
    const original = error.config as RetryableConfig | undefined
    const status = error.response?.status
    const code = error.response?.data?.code
    const url = original?.url ?? ''
    const isAuthEndpoint = AUTH_PATHS.some((path) => url.startsWith(path))

    // Disabled/locked account: immediately clear session without looping refresh.
    // Ordinary 403 permission failures (without ACCOUNT_UNAVAILABLE code) keep the session alive.
    if (status === 403 && code === ACCOUNT_UNAVAILABLE_CODE && !isAuthEndpoint) {
      authFailureHandler?.()
      return Promise.reject(error)
    }

    if (status === 401 && original && !original._retried && !isAuthEndpoint && refreshHandler) {
      original._retried = true
      const nextToken = await runSingleFlightRefresh(refreshHandler)
      if (nextToken) {
        original.headers.Authorization = `Bearer ${nextToken}`
        return api(original)
      }
      authFailureHandler?.()
    }
    return Promise.reject(error)
  },
)

export function extractErrorMessage(error: unknown, fallback = 'Something went wrong. Please try again.'): string {
  if (axios.isAxiosError<ProblemDetail>(error)) {
    const detail = error.response?.data?.detail
    if (detail) {
      return detail
    }
    if (error.message === 'Network Error') {
      return 'Cannot reach the server. Check your connection and try again.'
    }
  }
  return fallback
}

export async function fetchSystemStatus(): Promise<SystemStatus> {
  const { data } = await api.get<SystemStatus>('/system/status')
  return data
}
