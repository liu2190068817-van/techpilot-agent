<script setup lang="ts">
import { computed, nextTick, onMounted, ref } from 'vue'
import { marked } from 'marked'
import {
  Activity,
  Bot,
  ChevronDown,
  ChevronRight,
  Cpu,
  Database,
  FileText,
  Layers,
  MessageSquare,
  Plus,
  RefreshCw,
  Search,
  Send,
  Shield,
  Sparkles,
  Trash2,
  Upload,
  Wrench,
  X
} from 'lucide-vue-next'
import { api } from './api'
import type {
  AgentTrace,
  ChatMessage,
  ChatSession,
  DocumentSummary,
  HealthStatus,
  HybridSearchResult,
  OpsTicket,
  RetrievedChunk,
  ServiceMetric,
  TraceSummary
} from './types'

type ActiveTab = 'chat' | 'kb' | 'ops' | 'traces'

const activeTab = ref<ActiveTab>('chat')
const department = ref('all')
const health = ref<HealthStatus | null>(null)

const departments = [
  { value: 'all', label: '全部部门（管理员视角）' },
  { value: 'backend', label: '交易研发组 (backend)' },
  { value: 'sre', label: '运维 SRE 组 (sre)' },
  { value: 'security', label: '安全合规组 (security)' }
]

const starterPrompts = [
  {
    tag: '混合检索 RAG · 精确错误码',
    text: '报错 ERR_REDIS_LOCK_TIMEOUT 怎么排查？分布式锁看门狗和续期有什么规范？'
  },
  {
    tag: 'ReAct 多步编排 · 查监控 + 建工单',
    text: '帮我查一下 order-service 现在的运行状态和告警，如果异常就按规范建一张 P1 排查工单。'
  },
  {
    tag: '企业防幻觉 · 拒答边界测试',
    text: '请问公司内部火星殖民地量子数据库集群的默认端口和密码策略是什么？'
  },
  {
    tag: '发布 SOP · 引用溯源',
    text: '生产环境灰度发布和 5 分钟紧急回滚的触发阈值与操作步骤是什么？'
  }
]

// Sessions
function createSession(): ChatSession {
  return {
    id: 'sess-' + Math.random().toString(36).slice(2, 10),
    title: '新对话',
    department: department.value,
    messages: [],
    updatedAt: Date.now()
  }
}

const sessions = ref<ChatSession[]>([createSession()])
const activeSessionId = ref(sessions.value[0].id)
const activeSession = computed(
  () => sessions.value.find((s) => s.id === activeSessionId.value) || sessions.value[0]
)

const userInput = ref('')
const isStreaming = ref(false)
const chatScrollRef = ref<HTMLElement | null>(null)
const inspectedCitation = ref<RetrievedChunk | null>(null)

// KB State
const documents = ref<DocumentSummary[]>([])
const uploadDept = ref('all')
const isUploading = ref(false)
const uploadMsg = ref('')
const debugQuery = ref('ERR_REDIS_LOCK_TIMEOUT 分布式锁')
const debugResult = ref<HybridSearchResult | null>(null)
const isSearching = ref(false)

// Ops & Traces State
const metrics = ref<ServiceMetric[]>([])
const tickets = ref<OpsTicket[]>([])
const traces = ref<AgentTrace[]>([])
const traceSummary = ref<TraceSummary | null>(null)

function renderMd(content: string): string {
  return marked.parse(content || '', { breaks: true }) as string
}

async function scrollToBottom() {
  await nextTick()
  if (chatScrollRef.value) {
    chatScrollRef.value.scrollTop = chatScrollRef.value.scrollHeight
  }
}

function addNewSession() {
  const s = createSession()
  sessions.value.unshift(s)
  activeSessionId.value = s.id
  activeTab.value = 'chat'
}

async function clearCurrentMemory() {
  const s = activeSession.value
  try {
    await api.clearSession(s.id)
  } catch {
    // ignore
  }
  s.messages = []
  s.title = '新对话'
}

async function sendPrompt(text?: string) {
  const query = (text ?? userInput.value).trim()
  if (!query || isStreaming.value) return

  userInput.value = ''
  const session = activeSession.value
  if (session.messages.length === 0) {
    session.title = query.slice(0, 18) + (query.length > 18 ? '…' : '')
  }

  session.messages.push({
    id: 'u-' + Date.now(),
    role: 'user',
    content: query
  })

  const assistantMsg: ChatMessage = {
    id: 'a-' + Date.now(),
    role: 'assistant',
    content: '',
    steps: [],
    citations: [],
    streaming: true,
    showSteps: true
  }
  session.messages.push(assistantMsg)
  isStreaming.value = true
  await scrollToBottom()

  try {
    await api.streamChat(
      {
        sessionId: session.id,
        message: query,
        department: department.value
      },
      (event) => {
        if (event.type === 'token') {
          assistantMsg.content += event.detail || ''
        } else if (event.type === 'citations' && Array.isArray(event.data)) {
          assistantMsg.citations = event.data
        } else if (event.type === 'done') {
          assistantMsg.meta = event.data
          assistantMsg.streaming = false
        } else if (event.type === 'error') {
          assistantMsg.content += `\n\n> ⚠️ **执行异常**：${event.detail || '请检查后端日志或 API Key 配置'}`
          assistantMsg.streaming = false
        } else {
          assistantMsg.steps?.push(event)
        }
        scrollToBottom()
      }
    )
  } catch (err: any) {
    assistantMsg.content += `\n\n> ⚠️ **请求失败**：${err.message || err}`
  } finally {
    assistantMsg.streaming = false
    isStreaming.value = false
    await scrollToBottom()
  }
}

async function refreshHealth() {
  try {
    health.value = await api.getHealth()
  } catch {
    health.value = null
  }
}

async function loadDocuments() {
  try {
    documents.value = await api.listDocuments()
  } catch {
    // ignore
  }
}

async function handleFileUpload(e: Event) {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file) return
  isUploading.value = true
  uploadMsg.value = ''
  try {
    const doc = await api.uploadDocument(file, uploadDept.value)
    uploadMsg.value = `✅ 已入库《${doc.title}》，切分 ${doc.chunkCount} 个向量与全文切片（部门：${doc.department}）`
    await loadDocuments()
  } catch (err: any) {
    uploadMsg.value = `❌ 上传失败：${err.message}`
  } finally {
    isUploading.value = false
    input.value = ''
  }
}

async function handleDeleteDoc(id: number) {
  await api.deleteDocument(id)
  await loadDocuments()
}

async function runDebugSearch() {
  if (!debugQuery.value.trim()) return
  isSearching.value = true
  try {
    debugResult.value = await api.debugSearch(debugQuery.value.trim(), department.value)
  } finally {
    isSearching.value = false
  }
}

async function loadOpsData() {
  const [m, t] = await Promise.all([api.listMetrics(), api.listTickets()])
  metrics.value = m
  tickets.value = t
}

async function loadTraces() {
  const [list, sum] = await Promise.all([api.listTraces(40), api.getTraceSummary()])
  traces.value = list
  traceSummary.value = sum
}

function switchTab(tab: ActiveTab) {
  activeTab.value = tab
  if (tab === 'kb') loadDocuments()
  if (tab === 'ops') loadOpsData()
  if (tab === 'traces') loadTraces()
}

onMounted(() => {
  refreshHealth()
  loadDocuments()
})
</script>

<template>
  <div class="app-shell">
    <!-- Left Sidebar -->
    <aside class="sidebar">
      <div class="brand">
        <div class="brand-logo"><Cpu :size="18" /></div>
        <div>
          <div class="brand-title">TechPilot Agent</div>
          <div class="brand-sub">Enterprise RAG & Tool Platform</div>
        </div>
      </div>

      <nav class="nav-group">
        <button class="nav-btn" :class="{ active: activeTab === 'chat' }" @click="switchTab('chat')">
          <MessageSquare :size="16" /> AI 研发助手
        </button>
        <button class="nav-btn" :class="{ active: activeTab === 'kb' }" @click="switchTab('kb')">
          <Database :size="16" /> 知识库与混合检索
        </button>
        <button class="nav-btn" :class="{ active: activeTab === 'ops' }" @click="switchTab('ops')">
          <Wrench :size="16" /> 微服务状态与工单
        </button>
        <button class="nav-btn" :class="{ active: activeTab === 'traces' }" @click="switchTab('traces')">
          <Activity :size="16" /> 调用观测 (Trace)
        </button>
      </nav>

      <div class="dept-box">
        <div class="dept-label"><Shield :size="12" /> 部门权限 Pre-filtering</div>
        <select v-model="department" class="select-input">
          <option v-for="d in departments" :key="d.value" :value="d.value">{{ d.label }}</option>
        </select>
      </div>

      <div class="session-header">
        <span>会话历史 (Redis)</span>
        <button class="new-chat-btn" @click="addNewSession"><Plus :size="12" /> 新会话</button>
      </div>

      <div class="session-list">
        <div
          v-for="s in sessions"
          :key="s.id"
          class="session-item"
          :class="{ active: s.id === activeSessionId }"
          @click="activeSessionId = s.id; activeTab = 'chat'"
        >
          <span class="session-title">{{ s.title }}</span>
        </div>
      </div>

      <div class="health-footer">
        <div style="display:flex; justify-content:space-between; align-items:center;">
          <span>基础设施状态</span>
          <button style="background:none;border:none;color:var(--text-muted);cursor:pointer;" @click="refreshHealth">
            <RefreshCw :size="12" />
          </button>
        </div>
        <div class="health-pills">
          <span class="pill"><span class="dot" :class="health?.pgvector ? 'ok' : 'err'"></span>pgvector</span>
          <span class="pill"><span class="dot" :class="health?.redis ? 'ok' : 'err'"></span>Redis</span>
          <span class="pill"><span class="dot" :class="health?.llmConfigured ? 'ok' : 'warn'"></span>LLM Key</span>
        </div>
      </div>
    </aside>

    <!-- Main Area -->
    <main class="main-area">
      <!-- Topbar -->
      <header class="topbar">
        <div class="topbar-title">
          <template v-if="activeTab === 'chat'">
            <Bot :size="18" color="#818cf8" />
            <span>{{ activeSession.title }}</span>
            <span class="badge">权限域: {{ department }}</span>
            <span class="badge emerald">Hybrid RAG + ReAct</span>
          </template>
          <template v-else-if="activeTab === 'kb'">
            <Database :size="18" color="#818cf8" />
            <span>企业知识库管理 & 混合检索调试器</span>
          </template>
          <template v-else-if="activeTab === 'ops'">
            <Wrench :size="18" color="#818cf8" />
            <span>生产微服务监控指标 & 运维工单</span>
          </template>
          <template v-else>
            <Activity :size="18" color="#818cf8" />
            <span>Agent 全链路可观测性面板 (TTFT / Token / 拒答率)</span>
          </template>
        </div>

        <div style="display:flex; gap:8px;">
          <button v-if="activeTab === 'chat'" class="btn-ghost" @click="clearCurrentMemory">
            <Trash2 :size="13" /> 清空当前记忆
          </button>
          <button v-if="activeTab === 'ops'" class="btn-ghost" @click="loadOpsData">
            <RefreshCw :size="13" /> 刷新数据
          </button>
          <button v-if="activeTab === 'traces'" class="btn-ghost" @click="loadTraces">
            <RefreshCw :size="13" /> 刷新观测
          </button>
        </div>
      </header>

      <!-- TAB 1: CHAT -->
      <template v-if="activeTab === 'chat'">
        <div ref="chatScrollRef" class="chat-scroll">
          <div class="chat-container">
            <div v-if="activeSession.messages.length === 0" class="welcome-card">
              <div style="display:inline-flex;padding:10px;border-radius:14px;background:var(--accent-soft);color:#818cf8;margin-bottom:12px;">
                <Sparkles :size="24" />
              </div>
              <h2>TechPilot 企业级技术知识库与工具编排 Agent</h2>
              <p>
                集成向量 + 全文双路 RRF 混合检索、部门级 Pre-filtering 权限隔离、ReAct 多步工具编排与安全护栏、Redis 滑动窗口摘要记忆与 SSE 独立线程池流式输出。
              </p>
              <div class="starter-grid">
                <button
                  v-for="(item, idx) in starterPrompts"
                  :key="idx"
                  class="starter-btn"
                  @click="sendPrompt(item.text)"
                >
                  <div class="starter-tag">{{ item.tag }}</div>
                  <div class="starter-text">{{ item.text }}</div>
                </button>
              </div>
            </div>

            <div v-for="msg in activeSession.messages" :key="msg.id" class="msg-row" :class="msg.role">
              <div class="msg-bubble">
                <!-- ReAct Steps Timeline -->
                <div v-if="msg.role === 'assistant' && msg.steps && msg.steps.length > 0" class="steps-panel">
                  <button class="steps-toggle" @click="msg.showSteps = !msg.showSteps">
                    <span style="display:flex;align-items:center;gap:6px;">
                      <Layers :size="14" color="#818cf8" />
                      Agent 思考与工具编排轨迹（{{ msg.steps.length }} 步）
                    </span>
                    <component :is="msg.showSteps ? ChevronDown : ChevronRight" :size="14" />
                  </button>
                  <div v-if="msg.showSteps" class="steps-body">
                    <div v-for="(st, i) in msg.steps" :key="i" class="step-item">
                      <span class="step-icon">•</span>
                      <div>
                        <div class="step-title">{{ st.title }}</div>
                        <div v-if="st.detail" class="step-detail">{{ st.detail }}</div>
                      </div>
                    </div>
                  </div>
                </div>

                <!-- Message Content -->
                <div v-if="msg.role === 'user'">{{ msg.content }}</div>
                <div v-else class="markdown-body" v-html="renderMd(msg.content || (msg.streaming ? '正在推理中…' : ''))"></div>

                <!-- Citations -->
                <div v-if="msg.citations && msg.citations.length > 0" class="citations-bar">
                  <span style="font-size:12px;color:var(--text-muted);margin-right:4px;">引用来源：</span>
                  <button
                    v-for="(c, idx) in msg.citations"
                    :key="c.chunkId"
                    class="citation-chip"
                    @click="inspectedCitation = c"
                  >
                    <FileText :size="12" />
                    [{{ idx + 1 }}] {{ c.documentTitle }} · {{ c.sectionTitle }}
                  </button>
                </div>

                <!-- Metrics Footer -->
                <div v-if="msg.meta" class="meta-bar">
                  <span>TTFT: {{ msg.meta.ttftMs }}ms</span>
                  <span>总耗时: {{ msg.meta.totalLatencyMs }}ms</span>
                  <span>步数: {{ msg.meta.stepCount }}</span>
                  <span>估算 Token: {{ msg.meta.estimatedTokens }}</span>
                  <span v-if="msg.meta.refused" style="color:var(--amber);">已触发防幻觉拒答门控</span>
                </div>
              </div>
            </div>
          </div>
        </div>

        <div class="composer-wrap">
          <div class="composer-box">
            <textarea
              v-model="userInput"
              class="composer-input"
              rows="2"
              placeholder="输入技术规范问题、错误码、微服务状态查询或运维工单指令（Enter 发送，Shift+Enter 换行）..."
              @keydown.enter.exact.prevent="sendPrompt()"
            ></textarea>
            <button class="btn-primary" :disabled="isStreaming || !userInput.trim()" @click="sendPrompt()">
              <Send :size="14" /> {{ isStreaming ? '生成中…' : '发送' }}
            </button>
          </div>
        </div>
      </template>

      <!-- TAB 2: KNOWLEDGE BASE -->
      <div v-else-if="activeTab === 'kb'" class="page-scroll">
        <div class="page-inner">
          <div class="card">
            <div class="card-title">
              <span>上传企业文档（Markdown / PDF / TXT）</span>
              <div style="display:flex;align-items:center;gap:8px;">
                <span style="font-size:12px;color:var(--text-muted);">文档所属权限部门：</span>
                <select v-model="uploadDept" class="select-input" style="width:190px;">
                  <option value="all">all（全员可见）</option>
                  <option value="backend">backend（交易研发组）</option>
                  <option value="sre">sre（运维 SRE 组）</option>
                  <option value="security">security（安全合规组）</option>
                </select>
              </div>
            </div>
            <label class="upload-zone" style="display:block;cursor:pointer;">
              <input type="file" accept=".md,.markdown,.pdf,.txt" style="display:none;" @change="handleFileUpload" />
              <Upload :size="24" color="#818cf8" style="margin-bottom:8px;" />
              <div style="font-weight:500;">{{ isUploading ? '正在解析、递归切分并调用 Embedding 向量化入库…' : '点击选择 Markdown / PDF / TXT 文件上传入库' }}</div>
              <div style="font-size:12px;color:var(--text-muted);margin-top:4px;">
                自动执行标题感知递归切分（带 Overlap）+ pgvector 1024 维向量索引 + 中英文全文 tsvector 双索引
              </div>
            </label>
            <div v-if="uploadMsg" style="margin-top:10px;font-size:13px;">{{ uploadMsg }}</div>
          </div>

          <div class="card">
            <div class="card-title">
              <span>已入库文档列表（{{ documents.length }} 份）</span>
              <button class="btn-ghost" @click="loadDocuments"><RefreshCw :size="13" /> 刷新</button>
            </div>
            <table class="data-table">
              <thead>
                <tr>
                  <th>文档标题</th>
                  <th>类型</th>
                  <th>部门权限</th>
                  <th>切片数</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="doc in documents" :key="doc.id">
                  <td style="color:var(--text-primary);font-weight:500;">{{ doc.title }}</td>
                  <td><span class="badge">{{ doc.fileType }}</span></td>
                  <td><span class="badge emerald">{{ doc.department }}</span></td>
                  <td>{{ doc.chunkCount }}</td>
                  <td>
                    <button class="btn-ghost" style="color:var(--rose);" @click="handleDeleteDoc(doc.id)">
                      <Trash2 :size="12" /> 删除
                    </button>
                  </td>
                </tr>
                <tr v-if="documents.length === 0">
                  <td colspan="5" style="text-align:center;padding:24px;color:var(--text-muted);">
                    暂无文档，请上传 `sample-docs/` 下的示例技术文档体验混合检索。
                  </td>
                </tr>
              </tbody>
            </table>
          </div>

          <div class="card">
            <div class="card-title">混合检索调试器（双路召回 + RRF 融合 + 拒答阈值可视化）</div>
            <div style="display:flex;gap:10px;margin-bottom:14px;">
              <input v-model="debugQuery" class="input-text" style="flex:1;" placeholder="输入测试查询词，例如 ERR_REDIS_LOCK_TIMEOUT..." />
              <button class="btn-primary" :disabled="isSearching" @click="runDebugSearch">
                <Search :size="14" /> {{ isSearching ? '检索中…' : '执行混合检索' }}
              </button>
            </div>

            <div v-if="debugResult">
              <div style="margin-bottom:12px;">
                <span class="badge" :class="debugResult.refused ? 'amber' : 'emerald'">
                  {{ debugResult.refused ? '触发防幻觉拒答：' + debugResult.refusalReason : '检索通过阈值门控，命中 ' + debugResult.chunks.length + ' 条切片' }}
                </span>
              </div>
              <div style="display:flex;flex-direction:column;gap:10px;">
                <div v-for="(c, i) in debugResult.chunks" :key="c.chunkId" class="metric-card">
                  <div style="display:flex;justify-content:space-between;align-items:center;">
                    <strong>[{{ i + 1 }}] 《{{ c.documentTitle }}》 · {{ c.sectionTitle }}</strong>
                    <div style="display:flex;gap:6px;">
                      <span class="badge">Vector: {{ c.vectorScore.toFixed(3) }}</span>
                      <span class="badge emerald">FTS: {{ c.ftsScore.toFixed(3) }}</span>
                      <span class="badge amber">RRF: {{ c.rrfScore.toFixed(4) }}</span>
                    </div>
                  </div>
                  <div style="font-size:13px;color:var(--text-secondary);white-space:pre-wrap;">{{ c.content }}</div>
                </div>
              </div>
            </div>
          </div>
        </div>
      </div>

      <!-- TAB 3: OPS METRICS & TICKETS -->
      <div v-else-if="activeTab === 'ops'" class="page-scroll">
        <div class="page-inner">
          <div class="card">
            <div class="card-title">生产环境微服务实时指标（Agent `query_service_metrics` 工具数据源）</div>
            <div class="metrics-grid">
              <div v-for="m in metrics" :key="m.id" class="metric-card">
                <div style="display:flex;justify-content:space-between;align-items:center;">
                  <strong style="font-size:15px;">{{ m.service_name }}</strong>
                  <span
                    class="badge"
                    :class="m.status === 'HEALTHY' ? 'emerald' : m.status === 'WARNING' ? 'amber' : 'rose'"
                  >
                    {{ m.status }}
                  </span>
                </div>
                <div style="display:grid;grid-template-columns:repeat(3,1fr);gap:8px;font-size:12.5px;">
                  <div><div style="color:var(--text-muted);">错误率</div><strong>{{ m.error_rate_pct }}%</strong></div>
                  <div><div style="color:var(--text-muted);">P99 延迟</div><strong>{{ m.p99_latency_ms }}ms</strong></div>
                  <div><div style="color:var(--text-muted);">QPS</div><strong>{{ m.qps }}</strong></div>
                </div>
                <div style="font-size:12.5px;color:var(--text-secondary);background:rgba(11,15,25,0.5);padding:8px 10px;border-radius:8px;">
                  {{ m.recent_alert }}
                </div>
                <div style="font-size:11.5px;color:var(--text-muted);">负责团队：{{ m.owner_team }} · 环境：{{ m.env }}</div>
              </div>
            </div>
          </div>

          <div class="card">
            <div class="card-title">运维排查工单列表（Agent `create_ops_ticket` 工具实时落库）</div>
            <table class="data-table">
              <thead>
                <tr>
                  <th>工单编号</th>
                  <th>级别</th>
                  <th>微服务</th>
                  <th>标题</th>
                  <th>指派</th>
                  <th>状态</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="t in tickets" :key="t.id">
                  <td style="font-family:monospace;color:#a5b4fc;">{{ t.ticket_no }}</td>
                  <td><span class="badge" :class="t.severity === 'P0' || t.severity === 'P1' ? 'rose' : 'amber'">{{ t.severity }}</span></td>
                  <td>{{ t.service_name }}</td>
                  <td style="color:var(--text-primary);">{{ t.title }}</td>
                  <td>{{ t.assignee }}</td>
                  <td><span class="badge emerald">{{ t.status }}</span></td>
                </tr>
                <tr v-if="tickets.length === 0">
                  <td colspan="6" style="text-align:center;padding:24px;color:var(--text-muted);">
                    暂无工单。在「AI 研发助手」中让 Agent 排查 order-service 并建单，这里会立刻出现真实落库记录！
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
      </div>

      <!-- TAB 4: OBSERVABILITY TRACES -->
      <div v-else class="page-scroll">
        <div class="page-inner">
          <div class="kpi-grid">
            <div class="kpi-card">
              <div class="kpi-label">总调用次数</div>
              <div class="kpi-val">{{ traceSummary?.total_queries ?? 0 }}</div>
            </div>
            <div class="kpi-card">
              <div class="kpi-label">平均首字延迟 (TTFT)</div>
              <div class="kpi-val" style="color:#34d399;">{{ traceSummary?.avg_ttft_ms ?? 0 }}ms</div>
            </div>
            <div class="kpi-card">
              <div class="kpi-label">平均总耗时</div>
              <div class="kpi-val">{{ traceSummary?.avg_latency_ms ?? 0 }}ms</div>
            </div>
            <div class="kpi-card">
              <div class="kpi-label">防幻觉拒答次数</div>
              <div class="kpi-val" style="color:#fbbf24;">{{ traceSummary?.refused_count ?? 0 }}</div>
            </div>
            <div class="kpi-card">
              <div class="kpi-label">累计估算 Token</div>
              <div class="kpi-val" style="color:#a5b4fc;">{{ traceSummary?.total_tokens ?? 0 }}</div>
            </div>
          </div>

          <div class="card">
            <div class="card-title">最近 Agent 全链路调用追踪日志</div>
            <table class="data-table">
              <thead>
                <tr>
                  <th>用户问题</th>
                  <th>权限域</th>
                  <th>调用工具</th>
                  <th>步数</th>
                  <th>TTFT / 总耗时</th>
                  <th>拒答</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="tr in traces" :key="tr.id">
                  <td style="color:var(--text-primary);max-width:340px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">
                    {{ tr.userQuery }}
                  </td>
                  <td><span class="badge">{{ tr.department }}</span></td>
                  <td style="font-family:monospace;font-size:12px;">{{ tr.toolsUsed || '-' }}</td>
                  <td>{{ tr.stepCount }}</td>
                  <td>{{ tr.ttftMs }}ms / {{ tr.totalLatencyMs }}ms</td>
                  <td>
                    <span class="badge" :class="tr.refused ? 'amber' : 'emerald'">
                      {{ tr.refused ? '已拒答' : '正常' }}
                    </span>
                  </td>
                </tr>
                <tr v-if="traces.length === 0">
                  <td colspan="6" style="text-align:center;padding:24px;color:var(--text-muted);">
                    暂无追踪记录，在对话页提问后自动采集。
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
      </div>
    </main>

    <!-- Citation Inspector Modal -->
    <div v-if="inspectedCitation" class="modal-backdrop" @click.self="inspectedCitation = null">
      <div class="modal-card">
        <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:14px;">
          <div>
            <h3 style="font-size:16px;">《{{ inspectedCitation.documentTitle }}》</h3>
            <div style="font-size:12.5px;color:var(--text-muted);">
              章节：{{ inspectedCitation.sectionTitle }} · 权限部门：{{ inspectedCitation.department }}
            </div>
          </div>
          <button class="btn-ghost" @click="inspectedCitation = null"><X :size="14" /></button>
        </div>
        <div style="display:flex;gap:8px;margin-bottom:14px;">
          <span class="badge">向量相似度: {{ inspectedCitation.vectorScore.toFixed(3) }}</span>
          <span class="badge emerald">全文检索分: {{ inspectedCitation.ftsScore.toFixed(3) }}</span>
          <span class="badge amber">RRF 融合分: {{ inspectedCitation.rrfScore.toFixed(4) }}</span>
        </div>
        <div style="background:var(--bg-base);border:1px solid var(--border);border-radius:10px;padding:14px;white-space:pre-wrap;font-size:13.5px;line-height:1.7;">
          {{ inspectedCitation.content }}
        </div>
      </div>
    </div>
  </div>
</template>
