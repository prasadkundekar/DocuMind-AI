import { BookOpen, FileSearch, ShieldCheck } from 'lucide-react'
import type { ReactNode } from 'react'
import { Link } from 'react-router-dom'
import { Card } from '@/components/ui/card'

interface AuthLayoutProps {
  title: string
  subtitle: string
  children: ReactNode
}

const HIGHLIGHTS = [
  { icon: FileSearch, text: 'Private semantic search across your uploaded documents' },
  { icon: BookOpen, text: 'Grounded answers with verifiable page and section citations' },
  { icon: ShieldCheck, text: 'Strict per-user isolation and least-privilege data boundaries' },
]

export function AuthLayout({ title, subtitle, children }: AuthLayoutProps) {
  return (
    <div className="min-h-screen bg-background lg:grid lg:grid-cols-2">
      <aside className="hidden flex-col justify-between border-r border-border bg-surface px-12 py-12 lg:flex">
        <div className="flex items-center gap-3">
          <div className="flex h-10 w-10 items-center justify-center rounded-xl bg-primary text-sm font-semibold text-primary-foreground">
            DM
          </div>
          <div>
            <p className="text-lg font-semibold tracking-tight text-foreground">DocuMind AI</p>
            <p className="text-xs text-muted">Intelligent Document Workspace</p>
          </div>
        </div>

        <div className="max-w-md space-y-6">
          <h2 className="text-3xl font-semibold leading-tight tracking-tight text-foreground">
            Your documents. Your knowledge. One intelligent workspace.
          </h2>
          <p className="text-base leading-relaxed text-muted">
            Organize private files, search faster, and ask questions answered strictly from your own knowledge base.
          </p>
          <ul className="space-y-4 pt-2">
            {HIGHLIGHTS.map(({ icon: Icon, text }) => (
              <li key={text} className="flex items-start gap-3 text-sm text-foreground">
                <span className="mt-0.5 flex h-6 w-6 shrink-0 items-center justify-center rounded-md bg-primary/10 text-primary">
                  <Icon className="h-4 w-4" aria-hidden="true" />
                </span>
                <span>{text}</span>
              </li>
            ))}
          </ul>
        </div>

        <div className="flex items-center justify-between text-xs text-muted">
          <span>DocuMind AI Workspace</span>
          <Link to="/status" className="underline-offset-4 hover:text-foreground hover:underline">
            System status
          </Link>
        </div>
      </aside>

      <main className="flex min-h-screen flex-col items-center justify-center px-6 py-12">
        <div className="w-full max-w-md space-y-6">
          <div className="flex items-center justify-center gap-2.5 lg:hidden">
            <div className="flex h-9 w-9 items-center justify-center rounded-lg bg-primary text-sm font-semibold text-primary-foreground">
              DM
            </div>
            <span className="text-xl font-semibold tracking-tight text-foreground">DocuMind AI</span>
          </div>

          <Card className="p-8">
            <header className="mb-6 space-y-1.5">
              <h1 className="text-2xl font-semibold tracking-tight text-foreground">{title}</h1>
              <p className="text-sm text-muted">{subtitle}</p>
            </header>
            {children}
          </Card>

          <p className="text-center text-xs text-muted lg:hidden">
            <Link to="/status" className="underline-offset-4 hover:text-foreground hover:underline">
              Check system status
            </Link>
          </p>
        </div>
      </main>
    </div>
  )
}

