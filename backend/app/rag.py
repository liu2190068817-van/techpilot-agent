import io
import re
from dataclasses import dataclass
from typing import Any

from pypdf import PdfReader

from app.config import settings
from app.db import get_conn
from app.llm import llm_client

HEADING_RE = re.compile(r"^(#{1,4})\s+(.+)$")
TOKEN_RE = re.compile(r"[A-Za-z0-9_./:-]+|[\u4e00-\u9fa5]+")


@dataclass
class TextChunk:
    index: int
    section_title: str
    content: str


@dataclass
class RetrievedChunk:
    chunk_id: int
    document_id: int
    document_title: str
    department: str
    section_title: str
    content: str
    vector_score: float = 0.0
    fts_score: float = 0.0
    rrf_score: float = 0.0

    def to_camel_dict(self) -> dict[str, Any]:
        return {
            "chunkId": self.chunk_id,
            "documentId": self.document_id,
            "documentTitle": self.document_title,
            "department": self.department,
            "sectionTitle": self.section_title,
            "content": self.content,
            "vectorScore": round(self.vector_score, 6),
            "ftsScore": round(self.fts_score, 6),
            "rrfScore": round(self.rrf_score, 6),
        }


@dataclass
class HybridSearchResult:
    query: str
    department: str
    refused: bool
    refusal_reason: str | None
    chunks: list[RetrievedChunk]

    def to_camel_dict(self) -> dict[str, Any]:
        return {
            "query": self.query,
            "department": self.department,
            "refused": self.refused,
            "refusalReason": self.refusal_reason,
            "chunks": [c.to_camel_dict() for c in self.chunks],
        }


def parse_document(file_name: str, data: bytes) -> tuple[str, str, str]:
    if not file_name or not data:
        raise ValueError("上传文件内容不能为空")
    base = file_name.replace("\\", "/").split("/")[-1]
    title = base.rsplit(".", 1)[0] if "." in base else base
    lower = base.lower()
    if lower.endswith(".pdf"):
        reader = PdfReader(io.BytesIO(data))
        text = "\n".join((page.extract_text() or "") for page in reader.pages)
        return title, "pdf", text
    if lower.endswith((".md", ".markdown")):
        return title, "markdown", data.decode("utf-8", errors="replace")
    if lower.endswith(".txt"):
        return title, "txt", data.decode("utf-8", errors="replace")
    raise ValueError(f"暂不支持的文件类型，仅支持 .md / .pdf / .txt: {file_name}")


def split_markdown_chunks(text: str, chunk_size: int = 500, chunk_overlap: int = 80) -> list[TextChunk]:
    """标题感知 + 段落递归切分（带 Overlap 重叠窗口）。"""
    if not text or not text.strip():
        return []
    safe_size = max(120, chunk_size)
    safe_overlap = min(max(0, chunk_overlap), safe_size // 3)

    normalized = text.replace("\r\n", "\n").replace("\r", "\n")
    sections: list[tuple[str, str]] = []
    cur_title = "概述"
    cur_lines: list[str] = []

    for line in normalized.split("\n"):
        m = HEADING_RE.match(line.strip())
        if m:
            if cur_lines:
                body = "\n".join(cur_lines).strip()
                if body:
                    sections.append((cur_title, body))
                cur_lines = []
            cur_title = m.group(2).strip()
            cur_lines.append(line)
        else:
            cur_lines.append(line)
    if cur_lines:
        body = "\n".join(cur_lines).strip()
        if body:
            sections.append((cur_title, body))

    chunks: list[TextChunk] = []
    idx = 0
    for sec_title, body in sections:
        for piece in _recursive_split(body, safe_size, safe_overlap):
            trimmed = piece.strip()
            if trimmed:
                chunks.append(TextChunk(index=idx, section_title=sec_title, content=trimmed))
                idx += 1
    return chunks


def _recursive_split(text: str, chunk_size: int, overlap: int) -> list[str]:
    if len(text) <= chunk_size:
        return [text]
    paragraphs = [p.strip() for p in re.split(r"\n\s*\n", text) if p.strip()]
    result: list[str] = []
    buf = ""

    for p in paragraphs:
        if len(p) > chunk_size:
            if buf:
                result.append(buf.strip())
                buf = ""
            result.extend(_sliding_window_split(p, chunk_size, overlap))
            continue
        if buf and len(buf) + len(p) + 2 > chunk_size:
            emitted = buf.strip()
            result.append(emitted)
            buf = (emitted[-overlap:] + "\n") if (overlap > 0 and len(emitted) > overlap) else ""
        buf = (buf + "\n\n" + p) if buf else p

    if buf.strip():
        result.append(buf.strip())
    return result


def _sliding_window_split(text: str, chunk_size: int, overlap: int) -> list[str]:
    pieces: list[str] = []
    start = 0
    step = max(1, chunk_size - overlap)
    while start < len(text):
        end = min(len(text), start + chunk_size)
        if end < len(text):
            for i in range(end - 1, start + (end - start) // 2, -1):
                if text[i] in "。！？\n;.":
                    end = i + 1
                    break
        pieces.append(text[start:end].strip())
        if end >= len(text):
            break
        start = max(start + 1, end - overlap)
        if end - start > step + overlap:
            start = min(len(text), start + step)
    return pieces


def tokenize_for_index(text: str) -> str:
    """中英文混合分词：完整保留精确错误码/配置项，并对中文提取 bigram。"""
    return " ".join(_extract_tokens(text, deduplicate=False))


def build_ts_query(query: str) -> str:
    tokens = _extract_tokens(query, deduplicate=True)[:24]
    sanitized = [re.sub(r"[^a-z0-9_\u4e00-\u9fa5]", "", t) for t in tokens]
    sanitized = [t for t in sanitized if t]
    return " | ".join(sanitized)


def _extract_tokens(text: str, deduplicate: bool) -> list[str]:
    if not text or not text.strip():
        return []
    raw: list[str] = []
    for seg in TOKEN_RE.findall(text):
        if "\u4e00" <= seg[0] <= "\u9fa5":
            if len(seg) == 1:
                raw.append(seg)
            else:
                for i in range(len(seg) - 1):
                    raw.append(seg[i : i + 2])
        else:
            low = seg.lower()
            raw.append(low)
            if any(ch in low for ch in "_-./:"):
                for part in re.split(r"[_\-./:]+", low):
                    if len(part) >= 2:
                        raw.append(part)
    if not deduplicate:
        return raw
    return list(dict.fromkeys(raw))


def fuse_with_rrf(
    vector_hits: list[RetrievedChunk],
    fts_hits: list[RetrievedChunk],
    rrf_k: int = 60,
    final_top_k: int = 4,
) -> list[RetrievedChunk]:
    """纯函数实现 RRF 倒数排名融合：score(d) = Σ 1 / (k + rank_i(d))。"""
    merged: dict[int, RetrievedChunk] = {}

    for rank, hit in enumerate(vector_hits, start=1):
        cand = merged.get(hit.chunk_id)
        if cand is None:
            cand = RetrievedChunk(
                chunk_id=hit.chunk_id,
                document_id=hit.document_id,
                document_title=hit.document_title,
                department=hit.department,
                section_title=hit.section_title,
                content=hit.content,
            )
            merged[hit.chunk_id] = cand
        cand.vector_score = max(cand.vector_score, hit.vector_score)
        cand.rrf_score += 1.0 / (rrf_k + rank)

    for rank, hit in enumerate(fts_hits, start=1):
        cand = merged.get(hit.chunk_id)
        if cand is None:
            cand = RetrievedChunk(
                chunk_id=hit.chunk_id,
                document_id=hit.document_id,
                document_title=hit.document_title,
                department=hit.department,
                section_title=hit.section_title,
                content=hit.content,
            )
            merged[hit.chunk_id] = cand
        cand.fts_score = max(cand.fts_score, hit.fts_score)
        cand.rrf_score += 1.0 / (rrf_k + rank)

    ranked = sorted(merged.values(), key=lambda c: (c.rrf_score, c.vector_score), reverse=True)
    return ranked[:final_top_k]


def _vector_literal(vec: list[float]) -> str:
    return "[" + ",".join(f"{x:.6f}" for x in vec) + "]"


def _normalize_dept(dept: str | None) -> str:
    return (dept or "all").strip().lower() or "all"


class HybridRagService:
    def ingest(self, file_name: str, file_bytes: bytes, department: str = "all") -> dict[str, Any]:
        safe_dept = _normalize_dept(department)
        title, file_type, text = parse_document(file_name, file_bytes)
        chunks = split_markdown_chunks(text, settings.rag_chunk_size, settings.rag_chunk_overlap)
        if not chunks:
            raise ValueError("文档解析后无有效文本内容")

        texts_to_embed = [f"{c.section_title}\n{c.content}" for c in chunks]
        vectors = llm_client.embed_batch(texts_to_embed)

        with get_conn() as conn:
            with conn.cursor() as cur:
                cur.execute(
                    """
                    INSERT INTO kb_document (title, file_name, file_type, department, chunk_count)
                    VALUES (%s, %s, %s, %s, %s)
                    RETURNING id, title, file_name, file_type, department, chunk_count, created_at
                    """,
                    (title, file_name, file_type, safe_dept, len(chunks)),
                )
                doc = cur.fetchone()
                doc_id = doc["id"]

                for c, vec in zip(chunks, vectors):
                    cur.execute(
                        """
                        INSERT INTO kb_chunk
                        (document_id, document_title, department, chunk_index, section_title, content, content_tokens, embedding)
                        VALUES (%s, %s, %s, %s, %s, %s, %s, %s::vector)
                        """,
                        (
                            doc_id,
                            title,
                            safe_dept,
                            c.index,
                            c.section_title,
                            c.content,
                            tokenize_for_index(c.content),
                            _vector_literal(vec),
                        ),
                    )
        return _format_doc_row(doc)

    def list_documents(self) -> list[dict[str, Any]]:
        with get_conn() as conn:
            with conn.cursor() as cur:
                cur.execute(
                    "SELECT id, title, file_name, file_type, department, chunk_count, created_at FROM kb_document ORDER BY created_at DESC"
                )
                return [_format_doc_row(r) for r in cur.fetchall()]

    def delete_document(self, doc_id: int) -> bool:
        with get_conn() as conn:
            with conn.cursor() as cur:
                cur.execute("DELETE FROM kb_document WHERE id = %s", (doc_id,))
                return cur.rowcount > 0

    def vector_search_only(self, query: str, department: str = "all", top_k: int = 8) -> list[RetrievedChunk]:
        vec_lit = _vector_literal(llm_client.embed(query))
        safe_dept = _normalize_dept(department)
        dept_clause = "" if safe_dept == "all" else "AND (department = 'all' OR department = %s)"
        params: list[Any] = [vec_lit]
        if safe_dept != "all":
            params.append(safe_dept)
        params.extend([vec_lit, top_k])

        sql = f"""
            SELECT id, document_id, document_title, department, section_title, content,
                   (1 - (embedding <=> %s::vector)) AS vector_score
            FROM kb_chunk
            WHERE embedding IS NOT NULL {dept_clause}
            ORDER BY embedding <=> %s::vector ASC
            LIMIT %s
        """
        with get_conn() as conn:
            with conn.cursor() as cur:
                cur.execute(sql, params)
                rows = cur.fetchall()
        return [
            RetrievedChunk(
                chunk_id=r["id"],
                document_id=r["document_id"],
                document_title=r["document_title"],
                department=r["department"],
                section_title=r["section_title"],
                content=r["content"],
                vector_score=float(r["vector_score"]),
                fts_score=0.0,
                rrf_score=float(r["vector_score"]),
            )
            for r in rows
        ]

    def fts_search_only(self, query: str, department: str = "all", top_k: int = 8) -> list[RetrievedChunk]:
        ts_query = build_ts_query(query)
        if not ts_query:
            return []
        safe_dept = _normalize_dept(department)
        dept_clause = "" if safe_dept == "all" else "AND (department = 'all' OR department = %s)"
        params: list[Any] = [ts_query, ts_query]
        if safe_dept != "all":
            params.append(safe_dept)
        params.append(top_k)

        sql = f"""
            SELECT id, document_id, document_title, department, section_title, content,
                   ts_rank_cd(tsv, to_tsquery('simple', %s)) AS fts_score
            FROM kb_chunk
            WHERE tsv @@ to_tsquery('simple', %s) {dept_clause}
            ORDER BY fts_score DESC
            LIMIT %s
        """
        with get_conn() as conn:
            with conn.cursor() as cur:
                cur.execute(sql, params)
                rows = cur.fetchall()
        return [
            RetrievedChunk(
                chunk_id=r["id"],
                document_id=r["document_id"],
                document_title=r["document_title"],
                department=r["department"],
                section_title=r["section_title"],
                content=r["content"],
                vector_score=0.0,
                fts_score=float(r["fts_score"]),
                rrf_score=float(r["fts_score"]),
            )
            for r in rows
        ]

    def hybrid_search(self, query: str, department: str = "all") -> HybridSearchResult:
        safe_dept = _normalize_dept(department)
        vec_hits = self.vector_search_only(query, safe_dept, settings.rag_vector_top_k)
        fts_hits = self.fts_search_only(query, safe_dept, settings.rag_fts_top_k)
        fused = fuse_with_rrf(vec_hits, fts_hits, settings.rag_rrf_k, settings.rag_final_top_k)

        if not fused:
            return HybridSearchResult(query, safe_dept, True, "知识库中未检索到与当前问题相关的内容（可能超出当前部门权限或尚未录入）", [])

        max_vec = max(c.vector_score for c in fused)
        max_fts = max(c.fts_score for c in fused)
        max_rrf = fused[0].rrf_score

        # 双门控拒答策略：向量相似度低于 0.58 且未命中精确强关键词（fts >= 1.0），触发拒答防幻觉
        low_semantic = max_vec < settings.rag_min_vector_similarity
        strong_exact_keyword = max_fts >= settings.rag_strong_fts_threshold
        low_rrf = max_rrf < settings.rag_min_rrf_score

        if (low_semantic and not strong_exact_keyword) or low_rrf:
            reason = (
                f"相关性低于安全阈值（maxVector={max_vec:.3f} < {settings.rag_min_vector_similarity:.2f}, "
                f"maxFts={max_fts:.3f}, maxRrf={max_rrf:.4f}），触发拒答以防幻觉"
            )
            return HybridSearchResult(query, safe_dept, True, reason, fused)

        return HybridSearchResult(query, safe_dept, False, None, fused)


def _format_doc_row(row: dict[str, Any]) -> dict[str, Any]:
    created = row.get("created_at")
    return {
        "id": row["id"],
        "title": row["title"],
        "fileName": row["file_name"],
        "fileType": row["file_type"],
        "department": row["department"],
        "chunkCount": row["chunk_count"],
        "createdAt": created.isoformat() if created else None,
    }


rag_service = HybridRagService()
