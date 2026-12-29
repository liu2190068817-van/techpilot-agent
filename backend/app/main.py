import asyncio
from contextlib import asynccontextmanager
import json
import uuid
from typing import Any

from fastapi import FastAPI, File, HTTPException, Query, UploadFile
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import StreamingResponse
from pydantic import BaseModel, Field

from app.agent import make_event, orchestrator
from app.db import close_resources, get_conn, get_redis
from app.llm import llm_client
from app.memory import memory_service
from app.rag import rag_service
from app.trace import trace_repo


@asynccontextmanager
async def lifespan(_app: FastAPI):
    yield
    close_resources()


app = FastAPI(
    title="TechPilot Enterprise AI Agent Platform",
    version="0.2.0",
    lifespan=lifespan,
)

app.add_middleware(
    CORSMiddleware,
    allow_origin_regex=r"^https?://(localhost|127\.0\.0\.1)(:\d+)?$",
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)


class ChatRequest(BaseModel):
    sessionId: str | None = None
    message: str = Field(..., min_length=1)
    department: str = "all"


class EvalRequest(BaseModel):
    mode: str = Field(..., min_length=1)
    query: str = Field(..., min_length=1)
    department: str = "all"


@app.get("/api/health")
def health() -> dict[str, Any]:
    res: dict[str, Any] = {"status": "UP"}
    pg_ok = False
    pgvector_ok = False
    try:
        with get_conn() as conn:
            with conn.cursor() as cur:
                cur.execute("SELECT 1 AS ok")
                pg_ok = cur.fetchone()["ok"] == 1
                cur.execute("SELECT COUNT(*) AS cnt FROM pg_extension WHERE extname = 'vector'")
                pgvector_ok = cur.fetchone()["cnt"] > 0
    except Exception as exc:
        res["postgresError"] = str(exc)

    redis_ok = False
    try:
        redis_ok = bool(get_redis().ping())
    except Exception as exc:
        res["redisError"] = str(exc)

    res["postgres"] = pg_ok
    res["pgvector"] = pgvector_ok
    res["redis"] = redis_ok
    res["llmConfigured"] = llm_client.is_configured()
    return res


@app.get("/api/kb/documents")
def list_documents():
    return rag_service.list_documents()


@app.post("/api/kb/documents")
async def upload_document(file: UploadFile = File(...), department: str = Query("all")):
    data = await file.read()
    try:
        return await asyncio.to_thread(rag_service.ingest, file.filename or "untitled.md", data, department)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc


@app.delete("/api/kb/documents/{doc_id}")
def delete_document(doc_id: int):
    return {"deleted": rag_service.delete_document(doc_id), "id": doc_id}


@app.get("/api/kb/search")
def debug_search(q: str = Query(..., min_length=1), department: str = Query("all")):
    return rag_service.hybrid_search(q, department).to_camel_dict()


@app.post("/api/chat/stream")
async def stream_chat(req: ChatRequest):
    session_id = (req.sessionId or "").strip() or f"sess-{uuid.uuid4().hex[:8]}"
    dept = (req.department or "all").strip() or "all"
    queue: asyncio.Queue[dict[str, Any] | None] = asyncio.Queue()
    loop = asyncio.get_running_loop()

    def run_worker() -> None:
        try:
            orchestrator.run_agent(
                session_id=session_id,
                user_query=req.message,
                department=dept,
                save_memory=True,
                on_event=lambda evt: loop.call_soon_threadsafe(queue.put_nowait, evt),
            )
        except Exception as exc:
            loop.call_soon_threadsafe(queue.put_nowait, make_event("error", "执行异常", str(exc)))
        finally:
            loop.call_soon_threadsafe(queue.put_nowait, None)

    # 独立工作线程执行慢 IO 推理，不阻塞 FastAPI/uvicorn 主事件循环
    asyncio.create_task(asyncio.to_thread(run_worker))

    async def event_generator():
        while True:
            evt = await queue.get()
            if evt is None:
                break
            payload = json.dumps(evt, ensure_ascii=False)
            yield f"event: {evt['type']}\ndata: {payload}\n\n"

    return StreamingResponse(
        event_generator(),
        media_type="text/event-stream",
        headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"},
    )


@app.post("/api/chat/sync")
async def sync_chat(req: ChatRequest):
    session_id = (req.sessionId or "").strip() or f"sess-{uuid.uuid4().hex[:8]}"
    dept = (req.department or "all").strip() or "all"
    return await asyncio.to_thread(orchestrator.run_agent, session_id, req.message, dept, True, None)


@app.delete("/api/chat/sessions/{session_id}")
def clear_session(session_id: str):
    memory_service.clear_session(session_id)
    return {"cleared": True, "sessionId": session_id}


@app.get("/api/ops/metrics")
def list_metrics():
    with get_conn() as conn:
        with conn.cursor() as cur:
            cur.execute(
                "SELECT id, service_name, env, error_rate_pct, p99_latency_ms, qps, status, recent_alert, owner_team, updated_at "
                "FROM service_incident_metric ORDER BY error_rate_pct DESC"
            )
            return cur.fetchall()


@app.get("/api/ops/tickets")
def list_tickets():
    with get_conn() as conn:
        with conn.cursor() as cur:
            cur.execute(
                "SELECT id, ticket_no, title, service_name, severity, description, assignee, status, created_at "
                "FROM ops_ticket ORDER BY created_at DESC LIMIT 50"
            )
            return cur.fetchall()


@app.get("/api/ops/traces")
def list_traces(limit: int = Query(30, ge=1, le=100)):
    return trace_repo.list_recent(limit)


@app.get("/api/ops/traces/summary")
def trace_summary():
    return trace_repo.summary_stats()


@app.post("/api/eval/run")
async def eval_run(req: EvalRequest):
    return await asyncio.to_thread(orchestrator.run_for_evaluation, req.mode, req.query, req.department)
