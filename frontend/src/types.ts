export interface HealthStatus {
  status: string
  postgres: boolean
  pgvector: boolean
  redis: boolean
  llmConfigured: boolean
}

export interface RetrievedChunk {
  chunkId: number
  documentId: number
  documentTitle: string
  department: string
  sectionTitle: string
  content: string
  vectorScore: number
  ftsScore: number
  rrfScore: number
}

export interface AgentStepEvent {
  type: 'thought' | 'tool_call' | 'tool_result' | 'citations' | 'token' | 'done' | 'error'
  title?: string
  detail?: string
  data?: any
  timestampMs: number
}

export interface ChatMessage {
  id: string
  role: 'user' | 'assistant'
  content: string
  steps?: AgentStepEvent[]
  citations?: RetrievedChunk[]
  meta?: {
    ttftMs?: number
    totalLatencyMs?: number
    stepCount?: number
    refused?: boolean
    toolsUsed?: string[]
    estimatedTokens?: number
  }
  streaming?: boolean
  showSteps?: boolean
}

export interface ChatSession {
  id: string
  title: string
  department: string
  messages: ChatMessage[]
  updatedAt: number
}

export interface DocumentSummary {
  id: number
  title: string
  fileName: string
  fileType: string
  department: string
  chunkCount: number
  createdAt: string
}

export interface HybridSearchResult {
  query: string
  department: string
  refused: boolean
  refusalReason?: string
  chunks: RetrievedChunk[]
}

export interface ServiceMetric {
  id: number
  service_name: string
  env: string
  error_rate_pct: number
  p99_latency_ms: number
  qps: number
  status: 'HEALTHY' | 'WARNING' | 'DEGRADED'
  recent_alert: string
  owner_team: string
}

export interface OpsTicket {
  id: number
  ticket_no: string
  title: string
  service_name: string
  severity: 'P0' | 'P1' | 'P2' | 'P3'
  description: string
  assignee: string
  status: string
  created_at: string
}

export interface AgentTrace {
  id: number
  sessionId: string
  userQuery: string
  mode: string
  department: string
  ttftMs: number
  totalLatencyMs: number
  stepCount: number
  toolsUsed: string
  refused: boolean
  estimatedTokens: number
  createdAt: string
}

export interface TraceSummary {
  total_queries: number
  avg_ttft_ms: number
  avg_latency_ms: number
  refused_count: number
  total_steps: number
  total_tokens: number
}
