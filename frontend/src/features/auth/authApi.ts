import { api, readCookie } from '@/lib/api'

export type UserRole = 'USER' | 'ADMIN'
export type UserStatus = 'ACTIVE' | 'DISABLED' | 'LOCKED'

export interface UserProfile {
  id: string
  email: string
  displayName: string
  role: UserRole
  status: UserStatus
  createdAt: string
}

export interface AuthResponse {
  accessToken: string
  tokenType: 'Bearer'
  expiresIn: number
  user: UserProfile
}

export interface LoginPayload {
  email: string
  password: string
}

export interface RegisterPayload {
  email: string
  password: string
  displayName: string
}

async function ensureCsrfCookie(): Promise<void> {
  if (!readCookie('XSRF-TOKEN')) {
    await api.get('/auth/csrf')
  }
}

export async function loginRequest(payload: LoginPayload): Promise<AuthResponse> {
  const { data } = await api.post<AuthResponse>('/auth/login', payload)
  return data
}

export async function registerRequest(payload: RegisterPayload): Promise<AuthResponse> {
  const { data } = await api.post<AuthResponse>('/auth/register', payload)
  return data
}

export async function refreshRequest(): Promise<AuthResponse> {
  await ensureCsrfCookie()
  const { data } = await api.post<AuthResponse>('/auth/refresh')
  return data
}

export async function logoutRequest(): Promise<void> {
  await ensureCsrfCookie()
  await api.post('/auth/logout')
}

export async function fetchMe(): Promise<UserProfile> {
  const { data } = await api.get<UserProfile>('/users/me')
  return data
}

