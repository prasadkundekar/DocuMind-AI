import { useQuery } from '@tanstack/react-query'
import { Button } from '@/components/ui/button'
import { fetchSystemStatus, type State } from '@/lib/api'

const SERVICES = [
  { key: 'backend', name: 'Application API', detail: 'Spring Boot' },
  { key: 'database', name: 'Database', detail: 'PostgreSQL with pgvector' },
  { key: 'aiService', name: 'AI service', detail: 'FastAPI, private network' },
] as const

const LABEL = { UP: 'Running', DEGRADED: 'Degraded', DOWN: 'Unavailable', UNKNOWN: 'Unknown' }

const SUMMARY = {
  UP: 'All services are running.',
  DEGRADED: 'The application is up, but AI features are unavailable.',
  DOWN: 'The database is unavailable, so the application cannot work.',
}

export function StatusPage() {
  const { data, isError, isPending, isFetching, refetch } = useQuery({
    queryKey: ['system-status'],
    queryFn: fetchSystemStatus,
    refetchInterval: 10_000,
  })
  // After a failed refresh, old results must not be shown as current.
  const current = isError ? undefined : data

  const headline = isPending
    ? 'Checking services…'
    : current
      ? SUMMARY[current.status]
      : 'Cannot reach the application API. Check that the backend is running.'

  return (
    <main className="mx-auto max-w-xl px-6 py-16">
      <h1 className="text-3xl font-semibold tracking-tight">DocuMind AI</h1>
      <p className="mt-1 text-muted">Your documents. Your knowledge. One intelligent workspace.</p>
      <p role="status" className="mt-10 text-lg">{headline}</p>

      <ul className="mt-4 divide-y divide-border border-y border-border">
        {SERVICES.map(({ key, name, detail }) => {
          const state: State | 'UNKNOWN' = current?.components[key] ?? (isError && key === 'backend' ? 'DOWN' : 'UNKNOWN')
          return (
            <li key={key} className="flex items-center justify-between gap-4 py-4">
              <div>
                <h2 className="font-medium">{name}</h2>
                <p className="text-sm text-muted">{detail}</p>
              </div>
              <span className={state === 'UP' ? 'text-up' : state === 'DOWN' ? 'text-down' : 'text-muted'}>
                {LABEL[state]}
              </span>
            </li>
          )
        })}
      </ul>

      <Button className="mt-6" disabled={isFetching} onClick={() => void refetch()}>
        {isFetching ? 'Checking…' : 'Check again'}
      </Button>
    </main>
  )
}
