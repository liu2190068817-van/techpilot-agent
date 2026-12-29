CREATE EXTENSION IF NOT EXISTS vector;

-- 1. 知识库文档表（含部门权限命名空间）
CREATE TABLE IF NOT EXISTS kb_document (
    id BIGSERIAL PRIMARY KEY,
    title VARCHAR(255) NOT NULL,
    file_name VARCHAR(255) NOT NULL,
    file_type VARCHAR(32) NOT NULL,
    department VARCHAR(64) NOT NULL DEFAULT 'all',
    chunk_count INT NOT NULL DEFAULT 0,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- 2. 文档切片表（向量 + 全文检索双索引 + 部门 Pre-filtering）
CREATE TABLE IF NOT EXISTS kb_chunk (
    id BIGSERIAL PRIMARY KEY,
    document_id BIGINT NOT NULL REFERENCES kb_document(id) ON DELETE CASCADE,
    document_title VARCHAR(255) NOT NULL,
    department VARCHAR(64) NOT NULL DEFAULT 'all',
    chunk_index INT NOT NULL,
    section_title VARCHAR(255),
    content TEXT NOT NULL,
    content_tokens TEXT NOT NULL,
    embedding vector(1024),
    tsv tsvector GENERATED ALWAYS AS (to_tsvector('simple', coalesce(section_title, '') || ' ' || content_tokens)) STORED,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_kb_chunk_doc_id ON kb_chunk(document_id);
CREATE INDEX IF NOT EXISTS idx_kb_chunk_dept ON kb_chunk(department);
CREATE INDEX IF NOT EXISTS idx_kb_chunk_tsv ON kb_chunk USING GIN (tsv);
CREATE INDEX IF NOT EXISTS idx_kb_chunk_embedding ON kb_chunk USING hnsw (embedding vector_cosine_ops);

-- 3. 业务结构化数据表：微服务运行指标/告警记录
CREATE TABLE IF NOT EXISTS service_incident_metric (
    id BIGSERIAL PRIMARY KEY,
    service_name VARCHAR(128) NOT NULL,
    env VARCHAR(32) NOT NULL DEFAULT 'prod',
    error_rate_pct DOUBLE PRECISION NOT NULL,
    p99_latency_ms INT NOT NULL,
    qps INT NOT NULL,
    status VARCHAR(32) NOT NULL,
    recent_alert TEXT,
    owner_team VARCHAR(64) NOT NULL,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- 4. 运维/研发工单表
CREATE TABLE IF NOT EXISTS ops_ticket (
    id BIGSERIAL PRIMARY KEY,
    ticket_no VARCHAR(64) NOT NULL UNIQUE,
    title VARCHAR(255) NOT NULL,
    service_name VARCHAR(128) NOT NULL,
    severity VARCHAR(16) NOT NULL,
    description TEXT NOT NULL,
    assignee VARCHAR(64) NOT NULL DEFAULT 'oncall-sre',
    status VARCHAR(32) NOT NULL DEFAULT 'OPEN',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- 5. Agent 调用全链路可观测性日志表
CREATE TABLE IF NOT EXISTS agent_trace_log (
    id BIGSERIAL PRIMARY KEY,
    session_id VARCHAR(128) NOT NULL,
    user_query TEXT NOT NULL,
    mode VARCHAR(32) NOT NULL,
    department VARCHAR(64) NOT NULL DEFAULT 'all',
    ttft_ms BIGINT NOT NULL DEFAULT 0,
    total_latency_ms BIGINT NOT NULL DEFAULT 0,
    step_count INT NOT NULL DEFAULT 0,
    tools_used TEXT,
    refused BOOLEAN NOT NULL DEFAULT FALSE,
    estimated_tokens INT NOT NULL DEFAULT 0,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_trace_created_at ON agent_trace_log(created_at DESC);

-- 预置演示用微服务运行指标数据（幂等插入）
INSERT INTO service_incident_metric (service_name, env, error_rate_pct, p99_latency_ms, qps, status, recent_alert, owner_team)
SELECT * FROM (VALUES
    ('order-service', 'prod', 4.85, 1820, 1450, 'DEGRADED', 'ERR_REDIS_LOCK_TIMEOUT 告警持续 12 分钟，分布式锁续期失败导致下单超时', '交易核心组'),
    ('payment-service', 'prod', 0.12, 145, 980, 'HEALTHY', '无活动告警', '支付结算组'),
    ('inventory-service', 'prod', 1.92, 680, 2100, 'WARNING', 'MySQL 热点 SKU 行锁等待升高，建议检查秒杀扣减预热缓存', '库存履约组'),
    ('user-auth-service', 'prod', 0.05, 42, 3200, 'HEALTHY', '无活动告警', '基础架构组'),
    ('gateway-service', 'prod', 0.35, 95, 6800, 'HEALTHY', '过去 1 小时触发 2 次限流保护（来源 IP 已自动封禁）', '网关平台组')
) AS v(service_name, env, error_rate_pct, p99_latency_ms, qps, status, recent_alert, owner_team)
WHERE NOT EXISTS (SELECT 1 FROM service_incident_metric LIMIT 1);
