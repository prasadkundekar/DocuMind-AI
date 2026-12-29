import { Activity, FileText, Home, LogOut } from 'lucide-react'
import { useState } from 'react'
import { Link, NavLink, useNavigate } from 'react-router-dom'
import { Button } from '@/components/ui/button'
import { useAuth } from '@/features/auth/AuthContext'
import { cn } from '@/lib/utils'

function navLinkClass({ isActive }: { isActive: boolean }): string {
  return cn(
    'inline-flex items-center gap-1.5 rounded-lg px-2.5 py-1.5 text-sm font-medium transition-colors sm:px-3',
    isActive
      ? 'bg-primary/10 text-primary'
      : 'text-muted hover:bg-background hover:text-foreground',
  )
}

export function AppHeader() {
  const { logout } = useAuth()
  const navigate = useNavigate()
  const [loggingOut, setLoggingOut] = useState(false)

  async function handleLogout() {
    setLoggingOut(true)
    try {
      await logout()
      navigate('/login', { replace: true })
    } finally {
      setLoggingOut(false)
    }
  }

  return (
    <header className="border-b border-border bg-surface">
      <div className="mx-auto flex max-w-7xl flex-wrap items-center justify-between gap-x-4 gap-y-2 px-4 py-3 sm:px-6">
        <Link
          to="/"
          className="flex min-w-0 items-center gap-2.5 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-primary"
        >
          <div className="flex h-9 w-9 shrink-0 items-center justify-center rounded-lg bg-primary text-sm font-semibold text-primary-foreground">
            DM
          </div>
          <div className="min-w-0">
            <p className="truncate text-base font-semibold leading-tight tracking-tight text-foreground">DocuMind AI</p>
            <p className="hidden text-xs text-muted sm:block">Private Document Workspace</p>
          </div>
        </Link>

        <div className="flex items-center gap-1.5 sm:order-3 sm:gap-2.5">
          <Link
            to="/status"
            aria-label="System status"
            className="inline-flex h-8 items-center gap-1.5 rounded-lg px-2 text-sm text-muted transition-colors hover:bg-background hover:text-foreground focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-primary sm:px-2.5"
          >
            <Activity className="h-4 w-4 shrink-0" aria-hidden="true" />
            <span className="hidden sm:inline">Status</span>
          </Link>
          <Button variant="outline" size="sm" onClick={() => void handleLogout()} disabled={loggingOut}>
            <LogOut className="h-4 w-4 shrink-0" aria-hidden="true" />
            <span>{loggingOut ? 'Signing out…' : 'Sign out'}</span>
          </Button>
        </div>

        <nav
          aria-label="Main navigation"
          className="flex w-full items-center gap-1 border-t border-border/70 pt-2 sm:order-2 sm:w-auto sm:border-t-0 sm:pt-0"
        >
          <NavLink to="/" end className={navLinkClass}>
            <Home className="h-4 w-4 shrink-0" aria-hidden="true" />
            <span>Workspace</span>
          </NavLink>
          <NavLink to="/documents" className={navLinkClass}>
            <FileText className="h-4 w-4 shrink-0" aria-hidden="true" />
            <span>Documents</span>
          </NavLink>
        </nav>
      </div>
    </header>
  )
}
