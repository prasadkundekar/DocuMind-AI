import { useQueryClient } from '@tanstack/react-query'
import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from 'react'
import { configureAuthInterceptors, runSingleFlightRefresh, setAccessToken } from '@/lib/api'
import {
  loginRequest,
  logoutRequest,
  refreshRequest,
  registerRequest,
  type AuthResponse,
  type LoginPayload,
  type RegisterPayload,
  type UserProfile,
} from './authApi'

interface AuthContextValue {
  user: UserProfile | null
  isAuthenticated: boolean
  isLoading: boolean
  login: (payload: LoginPayload) => Promise<void>
  register: (payload: RegisterPayload) => Promise<void>
  logout: () => Promise<void>
}

const AuthContext = createContext<AuthContextValue | null>(null)

export function AuthProvider({ children, skipInitialRefresh = false }: { children: ReactNode; skipInitialRefresh?: boolean }) {
  const queryClient = useQueryClient()
  const [user, setUser] = useState<UserProfile | null>(null)
  const [isLoading, setIsLoading] = useState(!skipInitialRefresh)
  const initializedRef = useRef(false)

  const applySession = useCallback((auth: AuthResponse) => {
    setAccessToken(auth.accessToken)
    setUser(auth.user)
  }, [])

  const clearSession = useCallback(() => {
    setAccessToken(null)
    setUser(null)
    queryClient.clear()
  }, [queryClient])

  const performRefresh = useCallback(async (): Promise<string | null> => {
    return runSingleFlightRefresh(async () => {
      try {
        const auth = await refreshRequest()
        applySession(auth)
        return auth.accessToken
      } catch {
        clearSession()
        return null
      }
    })
  }, [applySession, clearSession])

  useEffect(() => {
    configureAuthInterceptors({
      onRefresh: performRefresh,
      onAuthFailure: clearSession,
    })
  }, [performRefresh, clearSession])

  useEffect(() => {
    if (skipInitialRefresh || initializedRef.current) {
      return
    }
    initializedRef.current = true
    void performRefresh().finally(() => setIsLoading(false))
  }, [performRefresh, skipInitialRefresh])

  const login = useCallback(
    async (payload: LoginPayload) => {
      const auth = await loginRequest(payload)
      applySession(auth)
    },
    [applySession],
  )

  const register = useCallback(
    async (payload: RegisterPayload) => {
      const auth = await registerRequest(payload)
      applySession(auth)
    },
    [applySession],
  )

  const logout = useCallback(async () => {
    try {
      await logoutRequest()
    } finally {
      clearSession()
    }
  }, [clearSession])

  const value = useMemo<AuthContextValue>(
    () => ({
      user,
      isAuthenticated: user !== null,
      isLoading,
      login,
      register,
      logout,
    }),
    [user, isLoading, login, register, logout],
  )

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>
}

export function useAuth(): AuthContextValue {
  const ctx = useContext(AuthContext)
  if (!ctx) {
    throw new Error('useAuth must be used inside an AuthProvider.')
  }
  return ctx
}

