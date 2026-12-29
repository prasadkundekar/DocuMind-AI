import axios, { AxiosHeaders, type AxiosError, type AxiosRequestConfig, type InternalAxiosRequestConfig } from 'axios'

export type State = 'UP' | 'DEGRADED' | 'DOWN'

export interface SystemStatus {
  status: State
  components: { backend: State; database: State; aiService: State }
}

export interface PageResponse<T> {
  content: T[]
  page: number
  size: number
  totalElements: number
  totalPages: number
}

export interface ProblemDetail {
  title?: string
  status?: number
  detail?: string
  code?: string
  errors?: Record<string, string>
}

export interface MultipartRetryConfig extends AxiosRequestConfig {
  /** Optional factory to rebuild a fresh FormData payload if a 401 refresh triggers a retry. */
  buildFormData?: () => FormData
}

interface RetryableConfig extends InternalAxiosRequestConfig {
  _retried?: boolean
  buildFormData?: () => FormData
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

    if (status === 401 && original && !original._retried && !isAuthEndpoint && !original.signal?.aborted && refreshHandler) {
      original._retried = true
      const nextToken = await runSingleFlightRefresh(refreshHandler)
      if (nextToken && !original.signal?.aborted) {
        const headers = AxiosHeaders.from(original.headers)
        headers.set('Authorization', `Bearer ${nextToken}`)

        if (typeof original.buildFormData === 'function') {
          original.data = original.buildFormData()
          headers.delete('Content-Type')
        } else if (typeof FormData !== 'undefined' && original.data instanceof FormData) {
          // Clear any boundary header set on the previous attempt so the browser generates a fresh one.
          headers.delete('Content-Type')
        }

        original.headers = headers
        return api(original)
      }
      if (!nextToken) {
        authFailureHandler?.()
      }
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
    if (error.response?.status === 413) {
      return 'File exceeds the maximum allowed size of 25 MiB.'
    }
    if (error.message === 'Network Error') {
      return 'Cannot reach the server. Check your connection and try again.'
    }
  }
  return fallback
}

/** Extracts problem+json details from Axios blob error responses (e.g. failed downloads). */
export async function extractBlobErrorMessage(
  error: unknown,
  fallback = 'Something went wrong. Please try again.',
): Promise<string> {
  if (axios.isAxiosError(error)) {
    const data = error.response?.data
    if (typeof Blob !== 'undefined' && data instanceof Blob) {
      const contentType = String(error.response?.headers?.['content-type'] ?? '').toLowerCase()
      const looksJson =
        contentType.includes('json') || contentType.includes('problem+json') || data.type.toLowerCase().includes('json')
      if (looksJson) {
        try {
          const parsed = JSON.parse(await data.text()) as ProblemDetail
          if (parsed.detail) {
            return parsed.detail
          }
        } catch {
          // Fall through to status/generic fallback when blob body is not valid JSON.
        }
      }
      if (error.response?.status === 413) {
        return 'File exceeds the maximum allowed size of 25 MiB.'
      }
      if (error.response?.status === 404) {
        return 'The requested document was not found.'
      }
      return fallback
    }
  }
  return extractErrorMessage(error, fallback)
}

export async function fetchSystemStatus(): Promise<SystemStatus> {
  const { data } = await api.get<SystemStatus>('/system/status')
  return data
}
