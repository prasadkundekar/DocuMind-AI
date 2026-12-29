import { useQuery } from '@tanstack/react-query'
import { ArrowRight, FileText, ShieldCheck, User as UserIcon } from 'lucide-react'
import { Link } from 'react-router-dom'
import { AppHeader } from '@/components/layout/AppHeader'
import { Card } from '@/components/ui/card'
import { useAuth } from '@/features/auth/AuthContext'
import { fetchMe } from '@/features/auth/authApi'

export function WorkspacePage() {
  const { user } = useAuth()

  const profileQuery = useQuery({
    queryKey: ['user-me'],
    queryFn: fetchMe,
    placeholderData: user ?? undefined,
  })

  const profile = profileQuery.data ?? user

  const joinedDate = profile?.createdAt
    ? new Date(profile.createdAt).toLocaleDateString(undefined, {
        year: 'numeric',
        month: 'long',
        day: 'numeric',
      })
    : '—'

  return (
    <div className="min-h-screen bg-background">
      <AppHeader />

      <main className="mx-auto max-w-5xl space-y-6 px-4 py-8 sm:px-6 sm:py-10">
        <section className="space-y-1">
          <h1 className="text-2xl font-semibold tracking-tight text-foreground">
            Welcome, {profile?.displayName ?? 'User'}
          </h1>
          <p className="text-sm text-muted">
            Your account is active and secured. Manage your documents and collections below. Text extraction and cited Q&amp;A arrive in later phases.
          </p>
        </section>

        <Card className="p-6">
          <div className="flex flex-col justify-between gap-4 sm:flex-row sm:items-center">
            <div className="flex items-start gap-3">
              <span className="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg bg-primary/10 text-primary">
                <FileText className="h-5 w-5" aria-hidden="true" />
              </span>
              <div className="space-y-1">
                <h2 className="text-base font-semibold text-foreground">Documents &amp; Collections</h2>
                <p className="text-sm text-muted">
                  Upload PDF, DOCX, and TXT files up to 25 MiB, organize them into collections, and download them securely.
                </p>
              </div>
            </div>
            <Link
              to="/documents"
              className="inline-flex h-10 shrink-0 items-center justify-center gap-2 rounded-lg bg-primary px-4 text-sm font-medium text-primary-foreground transition-colors hover:bg-primary-hover focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-primary"
            >
              <span>Open library</span>
              <ArrowRight className="h-4 w-4" aria-hidden="true" />
            </Link>
          </div>
        </Card>

        <div className="grid gap-6 md:grid-cols-2">
          <Card className="p-6">
            <div className="mb-4 flex items-center gap-2.5">
              <span className="flex h-9 w-9 items-center justify-center rounded-lg bg-primary/10 text-primary">
                <UserIcon className="h-4 w-4" aria-hidden="true" />
              </span>
              <div>
                <h2 className="text-base font-semibold text-foreground">Account profile</h2>
                <p className="text-xs text-muted">Loaded securely via your authenticated session</p>
              </div>
            </div>

            <dl className="divide-y divide-border text-sm">
              <div className="flex items-center justify-between gap-4 py-3">
                <dt className="text-muted">Display name</dt>
                <dd className="font-medium text-foreground">{profile?.displayName ?? '—'}</dd>
              </div>
              <div className="flex items-center justify-between gap-4 py-3">
                <dt className="text-muted">Email</dt>
                <dd className="font-medium text-foreground">{profile?.email ?? '—'}</dd>
              </div>
              <div className="flex items-center justify-between gap-4 py-3">
                <dt className="text-muted">Role</dt>
                <dd>
                  <span className="inline-flex items-center rounded-full border border-border bg-background px-2.5 py-0.5 text-xs font-medium text-foreground">
                    {profile?.role ?? 'USER'}
                  </span>
                </dd>
              </div>
              <div className="flex items-center justify-between gap-4 py-3">
                <dt className="text-muted">Status</dt>
                <dd className="font-medium text-up">{profile?.status ?? 'ACTIVE'}</dd>
              </div>
              <div className="flex items-center justify-between gap-4 py-3">
                <dt className="text-muted">Member since</dt>
                <dd className="text-foreground">{joinedDate}</dd>
              </div>
            </dl>
          </Card>

          <Card className="flex flex-col justify-between p-6">
            <div>
              <div className="mb-4 flex items-center gap-2.5">
                <span className="flex h-9 w-9 items-center justify-center rounded-lg bg-up-surface text-up">
                  <ShieldCheck className="h-4 w-4" aria-hidden="true" />
                </span>
                <div>
                  <h2 className="text-base font-semibold text-foreground">Session security</h2>
                  <p className="text-xs text-muted">Active Phase 2 protections</p>
                </div>
              </div>
              <ul className="space-y-2.5 text-sm text-muted">
                <li>• Short-lived JWT access token held strictly in memory</li>
                <li>• Rotating HttpOnly refresh cookie with reuse detection</li>
                <li>• Double-submit CSRF token and origin validation</li>
                <li>• Account status checked on every protected request</li>
              </ul>
            </div>

            <div className="mt-6 border-t border-border pt-4">
              <Link to="/status" className="text-sm font-medium text-primary underline-offset-4 hover:underline">
                View public service status →
              </Link>
            </div>
          </Card>
        </div>
      </main>
    </div>
  )
}

