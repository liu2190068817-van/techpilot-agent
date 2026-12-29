from dataclasses import dataclass
from typing import Any, Callable, Iterator

from openai import OpenAI

from app.config import settings

MAX_EMBED_BATCH_SIZE = 10  # DashScope text-embedding-v3 单次最多 10 条


@dataclass
class ToolCallItem:
    id: str
    name: str
    arguments_json: str


@dataclass
class LlmChatResult:
    content: str
    tool_calls: list[ToolCallItem]
    prompt_tokens: int = 0
    completion_tokens: int = 0
    finish_reason: str = "stop"

    @property
    def total_tokens(self) -> int:
        return self.prompt_tokens + self.completion_tokens

    @property
    def has_tool_calls(self) -> bool:
        return len(self.tool_calls) > 0


class OpenAiCompatibleLlmClient:
    """基于官方 OpenAI Python SDK 封装的标准 OpenAI 兼容协议客户端。"""

    def __init__(self) -> None:
        self._client: OpenAI | None = None

    def is_configured(self) -> bool:
        key = (settings.llm_api_key or "").strip()
        return bool(key) and "your-dashscope-api-key" not in key

    def _get_client(self) -> OpenAI:
        if not self.is_configured():
            raise RuntimeError("尚未配置有效的大模型 API Key，请在 backend/.env 中配置 LLM_API_KEY。")
        if self._client is None:
            self._client = OpenAI(
                api_key=settings.llm_api_key,
                base_url=settings.llm_base_url.rstrip("/"),
                timeout=settings.llm_timeout_seconds,
            )
        return self._client

    def chat(
        self,
        messages: list[dict[str, Any]],
        tools: list[dict[str, Any]] | None = None,
        temperature: float = 0.2,
    ) -> LlmChatResult:
        client = self._get_client()
        kwargs: dict[str, Any] = {
            "model": settings.llm_chat_model,
            "messages": messages,
            "temperature": temperature,
        }
        if tools:
            kwargs["tools"] = tools
            kwargs["tool_choice"] = "auto"

        resp = client.chat.completions.create(**kwargs)
        choice = resp.choices[0]
        msg = choice.message
        tcs: list[ToolCallItem] = []
        if msg.tool_calls:
            for tc in msg.tool_calls:
                tcs.append(
                    ToolCallItem(
                        id=tc.id,
                        name=tc.function.name,
                        arguments_json=tc.function.arguments or "{}",
                    )
                )
        usage = resp.usage
        return LlmChatResult(
            content=msg.content or "",
            tool_calls=tcs,
            prompt_tokens=usage.prompt_tokens if usage else 0,
            completion_tokens=usage.completion_tokens if usage else 0,
            finish_reason=choice.finish_reason or "stop",
        )

    def stream_chat(
        self,
        messages: list[dict[str, Any]],
        temperature: float = 0.2,
        on_token: Callable[[str], None] | None = None,
    ) -> LlmChatResult:
        client = self._get_client()
        stream = client.chat.completions.create(
            model=settings.llm_chat_model,
            messages=messages,
            temperature=temperature,
            stream=True,
            stream_options={"include_usage": True},
        )
        chunks: list[str] = []
        prompt_tokens = 0
        completion_tokens = 0
        finish_reason = "stop"

        for event in stream:
            if getattr(event, "usage", None):
                prompt_tokens = event.usage.prompt_tokens or prompt_tokens
                completion_tokens = event.usage.completion_tokens or completion_tokens
            if event.choices:
                c0 = event.choices[0]
                if c0.finish_reason:
                    finish_reason = c0.finish_reason
                delta = c0.delta
                if delta and delta.content:
                    chunks.append(delta.content)
                    if on_token:
                        on_token(delta.content)

        full_text = "".join(chunks)
        if completion_tokens == 0 and full_text:
            completion_tokens = max(1, len(full_text) // 2)
        return LlmChatResult(
            content=full_text,
            tool_calls=[],
            prompt_tokens=prompt_tokens,
            completion_tokens=completion_tokens,
            finish_reason=finish_reason,
        )

    def embed(self, text: str) -> list[float]:
        return self.embed_batch([text])[0]

    def embed_batch(self, texts: list[str]) -> list[list[float]]:
        if not texts:
            return []
        client = self._get_client()
        all_vectors: list[list[float]] = []
        for i in range(0, len(texts), MAX_EMBED_BATCH_SIZE):
            batch = [t or "" for t in texts[i : i + MAX_EMBED_BATCH_SIZE]]
            resp = client.embeddings.create(
                model=settings.llm_embedding_model,
                input=batch,
                dimensions=settings.llm_embedding_dimensions,
            )
            for item in resp.data:
                all_vectors.append(list(item.embedding))
        return all_vectors


llm_client = OpenAiCompatibleLlmClient()
