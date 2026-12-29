import type {
  AgentStepEvent,
  AgentTrace,
  DocumentSummary,
  HealthStatus,
  HybridSearchResult,
  OpsTicket,
  ServiceMetric,
  TraceSummary
} from './types'

async function jsonFetch<T>(url: string, init?: RequestInit): Promise<T> {
  const res = await fetch(url, init)
  if (!res.ok) {
    let msg = `HTTP ${res.status}`
    try {
      const err = await res.json()
      if (err.error) msg = err.error
    } catch {
      // ignore
    }
    throw new Error(msg)
  }
  return res.json()
}

export const api = {
  getHealth: () => jsonFetch<HealthStatus>('/api/health'),

  listDocuments: () => jsonFetch<DocumentSummary[]>('/api/kb/documents'),

  uploadDocument: async (file: File, department: string): Promise<DocumentSummary> => {
    const form = new FormData()
    form.append('file', file)
    form.append('department', department)
    return jsonFetch<DocumentSummary>('/api/kb/documents', {
      method: 'POST',
      body: form
    })
  },

  deleteDocument: (id: number) =>
    jsonFetch<{ deleted: boolean }>(`/api/kb/documents/${id}`, { method: 'DELETE' }),

  debugSearch: (query: string, department: string) =>
    jsonFetch<HybridSearchResult>(
      `/api/kb/search?q=${encodeURIComponent(query)}&department=${encodeURIComponent(department)}`
    ),

  clearSession: (sessionId: string) =>
    jsonFetch<{ cleared: boolean }>(`/api/chat/sessions/${encodeURIComponent(sessionId)}`, {
      method: 'DELETE'
    }),

  listMetrics: () => jsonFetch<ServiceMetric[]>('/api/ops/metrics'),
  listTickets: () => jsonFetch<OpsTicket[]>('/api/ops/tickets'),
  listTraces: (limit = 30) => jsonFetch<AgentTrace[]>(`/api/ops/traces?limit=${limit}`),
  getTraceSummary: () => jsonFetch<TraceSummary>('/api/ops/traces/summary'),

  streamChat: async (
    payload: { sessionId: string; message: string; department: string },
    onEvent: (event: AgentStepEvent) => void,
    signal?: AbortSignal
  ): Promise<void> => {
    const res = await fetch('/api/chat/stream', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
      signal
    })
    if (!res.ok || !res.body) {
      throw new Error(`流式请求失败 (HTTP ${res.status})`)
    }

    const reader = res.body.getReader()
    const decoder = new TextDecoder('utf-8')
    let buffer = ''

    while (true) {
      const { value, done } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })
      const blocks = buffer.split('\n\n')
      buffer = blocks.pop() || ''

      for (const block of blocks) {
        const lines = block.split('\n')
        let dataLine = ''
        for (const line of lines) {
          if (line.startsWith('data:')) {
            dataLine += line.slice(5).trim()
          }
        }
        if (dataLine) {
          try {
            const parsed = JSON.parse(dataLine) as AgentStepEvent
            onEvent(parsed)
          } catch {
            // ignore malformed event
          }
        }
      }
    }
  }
}
