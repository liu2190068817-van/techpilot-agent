from dataclasses import dataclass
import json
from typing import Any

from app.config import settings
from app.db import get_redis
from app.llm import llm_client


@dataclass
class MemorySnapshot:
    summary: str
    recent_messages: list[dict[str, Any]]


class ConversationMemoryService:
    """
    基于 Redis 的多轮会话记忆与 Token 预算治理：
    - tp:mem:{session_id}:msgs (List)：存储近期原始对话消息；
    - tp:mem:{session_id}:summary (String)：存储超窗历史压缩摘要；
    - 滑动窗口 + 自动摘要压缩 + 24h TTL。
    """

    def _msgs_key(self, session_id: str) -> str:
        return f"tp:mem:{session_id}:msgs"

    def _summary_key(self, session_id: str) -> str:
        return f"tp:mem:{session_id}:summary"

    def load_context(self, session_id: str) -> MemorySnapshot:
        if not session_id:
            return MemorySnapshot("", [])
        try:
            r = get_redis()
            summary = r.get(self._summary_key(session_id)) or ""
            raw_list = r.lrange(self._msgs_key(session_id), 0, -1)
            messages: list[dict[str, Any]] = []
            for item in raw_list:
                obj = json.loads(item)
                messages.append({"role": obj["role"], "content": obj["content"]})
            return MemorySnapshot(summary=summary, recent_messages=messages)
        except Exception:
            return MemorySnapshot("", [])

    def append_turn(self, session_id: str, user_text: str, assistant_text: str) -> None:
        if not session_id:
            return
        try:
            r = get_redis()
            msg_key = self._msgs_key(session_id)
            ttl_sec = settings.memory_ttl_hours * 3600

            r.rpush(msg_key, json.dumps({"role": "user", "content": user_text}, ensure_ascii=False))
            r.rpush(msg_key, json.dumps({"role": "assistant", "content": assistant_text}, ensure_ascii=False))
            r.expire(msg_key, ttl_sec)

            size = r.llen(msg_key)
            if size >= settings.memory_summary_trigger_messages and size > settings.memory_window_messages:
                overflow = size - settings.memory_window_messages
                self._compress_overflow(session_id, overflow, ttl_sec)
        except Exception:
            pass

    def clear_session(self, session_id: str) -> None:
        if not session_id:
            return
        try:
            r = get_redis()
            r.delete(self._msgs_key(session_id), self._summary_key(session_id))
        except Exception:
            pass

    def _compress_overflow(self, session_id: str, overflow_count: int, ttl_sec: int) -> None:
        r = get_redis()
        msg_key = self._msgs_key(session_id)
        sum_key = self._summary_key(session_id)

        raw_overflow = r.lrange(msg_key, 0, overflow_count - 1)
        if not raw_overflow:
            return

        existing_summary = r.get(sum_key) or ""
        lines: list[str] = []
        for item in raw_overflow:
            try:
                obj = json.loads(item)
                lines.append(f"{obj['role']}: {obj['content']}")
            except Exception:
                pass
        transcript = "\n".join(lines)
        new_summary = self._summarize(existing_summary, transcript)
        r.set(sum_key, new_summary, ex=ttl_sec)
        r.ltrim(msg_key, overflow_count, -1)
        r.expire(msg_key, ttl_sec)

    def _summarize(self, existing_summary: str, transcript: str) -> str:
        max_chars = settings.memory_max_summary_chars
        if llm_client.is_configured():
            try:
                prompt = (
                    f"请将以下历史对话摘要与新增对话压缩为一段简洁的中文上下文摘要（不超过 {max_chars} 字）。\n"
                    "保留关键实体（微服务名、错误码、工单号、已确认的结论与待办），删除客套话。\n\n"
                    f"【已有摘要】\n{existing_summary or '无'}\n\n"
                    f"【新增对话】\n{transcript}"
                )
                resp = llm_client.chat(
                    [
                        {"role": "system", "content": "你是严谨的技术对话摘要压缩器。"},
                        {"role": "user", "content": prompt},
                    ],
                    temperature=0.1,
                )
                if resp.content.strip():
                    return resp.content.strip()[:max_chars]
            except Exception:
                pass
        merged = (f"{existing_summary}\n" if existing_summary else "") + transcript
        return merged.strip()[-max_chars:]


memory_service = ConversationMemoryService()
