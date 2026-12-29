package com.techpilot.rag;

import com.techpilot.config.TechPilotProperties;
import com.techpilot.llm.LlmClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 企业级混合检索 RAG 核心服务：
 * 1. 文档入库：解析 -> 标题/段落递归切分（带 Overlap）-> 批量向量化 + 中英文分词 -> 写入 pgvector；
 * 2. 双路召回：向量余弦相似度检索 + PostgreSQL tsvector 全文检索，均支持部门级 Pre-filtering 权限隔离；
 * 3. RRF 倒数排名融合：score(d) = sum(1 / (k + rank_i(d)))；
 * 4. 拒答防幻觉门控：当最高向量相似度与最高 RRF 融合分均低于阈值时，触发明确拒答。
 */
@Service
public class HybridRagService {

    private static final Logger log = LoggerFactory.getLogger(HybridRagService.class);

    private final JdbcTemplate jdbcTemplate;
    private final DocumentParser documentParser;
    private final TextChunker textChunker;
    private final ChineseTextTokenizer tokenizer;
    private final LlmClient llmClient;
    private final TechPilotProperties properties;

    public HybridRagService(
            JdbcTemplate jdbcTemplate,
            DocumentParser documentParser,
            TextChunker textChunker,
            ChineseTextTokenizer tokenizer,
            LlmClient llmClient,
            TechPilotProperties properties
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.documentParser = documentParser;
        this.textChunker = textChunker;
        this.tokenizer = tokenizer;
        this.llmClient = llmClient;
        this.properties = properties;
    }

    @Transactional
    public DocumentSummary ingest(String fileName, byte[] fileBytes, String department) {
        String safeDept = normalizeDepartment(department);
        DocumentParser.ParsedDocument parsed = documentParser.parse(fileName, fileBytes);
        List<TextChunker.TextChunk> chunks = textChunker.split(
                parsed.text(),
                properties.rag().chunkSize(),
                properties.rag().chunkOverlap()
        );
        if (chunks.isEmpty()) {
            throw new IllegalArgumentException("文档解析后无有效文本内容");
        }

        // 批量调用 Embedding 模型向量化
        List<String> textsToEmbed = chunks.stream()
                .map(c -> c.sectionTitle() + "\n" + c.content())
                .toList();
        List<float[]> vectors = llmClient.embedBatch(textsToEmbed);

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO kb_document (title, file_name, file_type, department, chunk_count) VALUES (?, ?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS
            );
            ps.setString(1, parsed.title());
            ps.setString(2, fileName);
            ps.setString(3, parsed.fileType());
            ps.setString(4, safeDept);
            ps.setInt(5, chunks.size());
            return ps;
        }, keyHolder);

        long docId = ((Number) keyHolder.getKeys().get("id")).longValue();

        String insertChunkSql = """
                INSERT INTO kb_chunk (document_id, document_title, department, chunk_index, section_title, content, content_tokens, embedding)
                VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS vector))
                """;
        for (int i = 0; i < chunks.size(); i++) {
            TextChunker.TextChunk c = chunks.get(i);
            String tokenText = tokenizer.tokenizeForIndex(c.content());
            String vecLiteral = toVectorLiteral(vectors.get(i));
            jdbcTemplate.update(
                    insertChunkSql,
                    docId,
                    parsed.title(),
                    safeDept,
                    c.index(),
                    c.sectionTitle(),
                    c.content(),
                    tokenText,
                    vecLiteral
            );
        }

        log.info("Ingested document '{}' (id={}, dept={}, chunks={})", parsed.title(), docId, safeDept, chunks.size());
        return getDocumentById(docId);
    }

    public List<DocumentSummary> listDocuments() {
        return jdbcTemplate.query(
                "SELECT id, title, file_name, file_type, department, chunk_count, created_at FROM kb_document ORDER BY created_at DESC",
                (rs, rowNum) -> {
                    Timestamp ts = rs.getTimestamp("created_at");
                    return new DocumentSummary(
                            rs.getLong("id"),
                            rs.getString("title"),
                            rs.getString("file_name"),
                            rs.getString("file_type"),
                            rs.getString("department"),
                            rs.getInt("chunk_count"),
                            ts != null ? ts.toLocalDateTime() : null
                    );
                }
        );
    }

    public DocumentSummary getDocumentById(long id) {
        return jdbcTemplate.queryForObject(
                "SELECT id, title, file_name, file_type, department, chunk_count, created_at FROM kb_document WHERE id = ?",
                (rs, rowNum) -> {
                    Timestamp ts = rs.getTimestamp("created_at");
                    return new DocumentSummary(
                            rs.getLong("id"),
                            rs.getString("title"),
                            rs.getString("file_name"),
                            rs.getString("file_type"),
                            rs.getString("department"),
                            rs.getInt("chunk_count"),
                            ts != null ? ts.toLocalDateTime() : null
                    );
                },
                id
        );
    }

    @Transactional
    public boolean deleteDocument(long id) {
        return jdbcTemplate.update("DELETE FROM kb_document WHERE id = ?", id) > 0;
    }

    /**
     * 单路向量检索（用于离线评测基线对比）。
     */
    public List<RetrievedChunk> vectorSearchOnly(String query, String department, int topK) {
        float[] queryVec = llmClient.embed(query);
        String vecLiteral = toVectorLiteral(queryVec);
        String safeDept = normalizeDepartment(department);

        String sql = buildDeptFilterClause(safeDept, """
                SELECT id, document_id, document_title, department, section_title, content,
                       (1 - (embedding <=> CAST(? AS vector))) AS vector_score
                FROM kb_chunk
                WHERE embedding IS NOT NULL %s
                ORDER BY embedding <=> CAST(? AS vector) ASC
                LIMIT ?
                """);

        List<Object> params = new ArrayList<>();
        params.add(vecLiteral);
        if (!"all".equals(safeDept)) {
            params.add(safeDept);
        }
        params.add(vecLiteral);
        params.add(topK);

        return jdbcTemplate.query(sql, (rs, rowNum) -> new RetrievedChunk(
                rs.getLong("id"),
                rs.getLong("document_id"),
                rs.getString("document_title"),
                rs.getString("department"),
                rs.getString("section_title"),
                rs.getString("content"),
                rs.getDouble("vector_score"),
                0.0,
                rs.getDouble("vector_score")
        ), params.toArray());
    }

    /**
     * 单路关键词全文检索（PostgreSQL tsvector + ts_rank_cd）。
     */
    public List<RetrievedChunk> ftsSearchOnly(String query, String department, int topK) {
        String tsQuery = tokenizer.buildTsQuery(query);
        if (!StringUtils.hasText(tsQuery)) {
            return List.of();
        }
        String safeDept = normalizeDepartment(department);
        String sql = buildDeptFilterClause(safeDept, """
                SELECT id, document_id, document_title, department, section_title, content,
                       ts_rank_cd(tsv, to_tsquery('simple', ?)) AS fts_score
                FROM kb_chunk
                WHERE tsv @@ to_tsquery('simple', ?) %s
                ORDER BY fts_score DESC
                LIMIT ?
                """);

        List<Object> params = new ArrayList<>();
        params.add(tsQuery);
        params.add(tsQuery);
        if (!"all".equals(safeDept)) {
            params.add(safeDept);
        }
        params.add(topK);

        return jdbcTemplate.query(sql, (rs, rowNum) -> new RetrievedChunk(
                rs.getLong("id"),
                rs.getLong("document_id"),
                rs.getString("document_title"),
                rs.getString("department"),
                rs.getString("section_title"),
                rs.getString("content"),
                0.0,
                rs.getDouble("fts_score"),
                rs.getDouble("fts_score")
        ), params.toArray());
    }

    /**
     * 核心：向量 + 全文双路召回 + RRF 倒数排名融合 + 相关性阈值拒答门控。
     */
    public HybridSearchResult hybridSearch(String query, String department) {
        TechPilotProperties.Rag cfg = properties.rag();
        String safeDept = normalizeDepartment(department);

        List<RetrievedChunk> vectorHits = vectorSearchOnly(query, safeDept, cfg.vectorTopK());
        List<RetrievedChunk> ftsHits = ftsSearchOnly(query, safeDept, cfg.ftsTopK());

        List<RetrievedChunk> fused = fuseWithRrf(vectorHits, ftsHits, cfg.rrfK(), cfg.finalTopK());
        if (fused.isEmpty()) {
            return new HybridSearchResult(query, safeDept, true, "知识库中未检索到与当前问题相关的内容（可能超出当前部门权限或尚未录入）", List.of());
        }

        double maxVectorScore = fused.stream().mapToDouble(RetrievedChunk::vectorScore).max().orElse(0.0);
        double maxFtsScore = fused.stream().mapToDouble(RetrievedChunk::ftsScore).max().orElse(0.0);
        double maxRrfScore = fused.get(0).rrfScore();

        // 双门控拒答策略：若向量语义相似度低于阈值，且关键词也未达到精确强匹配（如精确错误码命中），则触发拒答防幻觉
        boolean lowSemantic = maxVectorScore < cfg.minVectorSimilarity();
        boolean strongExactKeyword = maxFtsScore >= 1.0;
        boolean lowRrf = maxRrfScore < cfg.minRrfScore();

        if ((lowSemantic && !strongExactKeyword) || lowRrf) {
            String reason = String.format(
                    "相关性低于安全阈值（maxVector=%.3f < %.2f, maxFts=%.3f, maxRrf=%.4f），触发拒答以防幻觉",
                    maxVectorScore, cfg.minVectorSimilarity(), maxFtsScore, maxRrfScore
            );
            return new HybridSearchResult(query, safeDept, true, reason, fused);
        }

        return new HybridSearchResult(query, safeDept, false, null, fused);
    }

    /**
     * 纯函数实现的 RRF (Reciprocal Rank Fusion) 融合算法，方便单元测试直接验证排序逻辑。
     */
    public List<RetrievedChunk> fuseWithRrf(
            List<RetrievedChunk> vectorHits,
            List<RetrievedChunk> ftsHits,
            int rrfK,
            int finalTopK
    ) {
        Map<Long, MutableCandidate> map = new HashMap<>();

        for (int i = 0; i < vectorHits.size(); i++) {
            RetrievedChunk hit = vectorHits.get(i);
            int rank = i + 1;
            MutableCandidate c = map.computeIfAbsent(hit.chunkId(), k -> new MutableCandidate(hit));
            c.vectorScore = Math.max(c.vectorScore, hit.vectorScore());
            c.rrfScore += 1.0 / (rrfK + rank);
        }

        for (int i = 0; i < ftsHits.size(); i++) {
            RetrievedChunk hit = ftsHits.get(i);
            int rank = i + 1;
            MutableCandidate c = map.computeIfAbsent(hit.chunkId(), k -> new MutableCandidate(hit));
            c.ftsScore = Math.max(c.ftsScore, hit.ftsScore());
            c.rrfScore += 1.0 / (rrfK + rank);
        }

        return map.values().stream()
                .sorted(Comparator.comparingDouble((MutableCandidate c) -> c.rrfScore).reversed()
                        .thenComparing(Comparator.comparingDouble((MutableCandidate c) -> c.vectorScore).reversed()))
                .limit(finalTopK)
                .map(c -> new RetrievedChunk(
                        c.base.chunkId(),
                        c.base.documentId(),
                        c.base.documentTitle(),
                        c.base.department(),
                        c.base.sectionTitle(),
                        c.base.content(),
                        c.vectorScore,
                        c.ftsScore,
                        c.rrfScore
                ))
                .toList();
    }

    private String buildDeptFilterClause(String safeDept, String sqlTemplate) {
        if ("all".equals(safeDept)) {
            return String.format(sqlTemplate, "");
        }
        // 企业级 Pre-filtering：只能检索通用文档 ('all') 以及本部门专属文档
        return String.format(sqlTemplate, "AND (department = 'all' OR department = ?)");
    }

    private String normalizeDepartment(String department) {
        if (!StringUtils.hasText(department)) {
            return "all";
        }
        return department.trim().toLowerCase();
    }

    public static String toVectorLiteral(float[] vector) {
        StringBuilder sb = new StringBuilder(vector.length * 8);
        sb.append('[');
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(vector[i]);
        }
        sb.append(']');
        return sb.toString();
    }

    private static class MutableCandidate {
        final RetrievedChunk base;
        double vectorScore;
        double ftsScore;
        double rrfScore;

        MutableCandidate(RetrievedChunk base) {
            this.base = base;
            this.vectorScore = 0.0;
            this.ftsScore = 0.0;
            this.rrfScore = 0.0;
        }
    }
}
