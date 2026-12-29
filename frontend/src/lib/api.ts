import axios from 'axios'

export type State = 'UP' | 'DEGRADED' | 'DOWN'

export interface SystemStatus {
  status: State
  components: { backend: State; database: State; aiService: State }
}

export const api = axios.create({ baseURL: '/api/v1', timeout: 10_000 })

export async function fetchSystemStatus(): Promise<SystemStatus> {
  const { data } = await api.get<SystemStatus>('/system/status')
  return data
}
