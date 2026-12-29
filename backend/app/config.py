from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_file=".env",
        env_file_encoding="utf-8",
        extra="ignore",
    )

    # PostgreSQL (pgvector) — 使用 TECHPILOT_DB_* 前缀，避免与本机全局 DB_* 环境变量冲突
    techpilot_db_url: str = "postgresql://techpilot:techpilot_dev_password@localhost:5432/techpilot"

    # Redis 7
    redis_host: str = "localhost"
    redis_port: int = 6379
    redis_password: str = ""

    # OpenAI 兼容协议大模型配置（支持阿里云百炼 / DeepSeek / 智谱 / OpenAI）
    llm_base_url: str = "https://dashscope.aliyuncs.com/compatible-mode/v1"
    llm_api_key: str = ""
    llm_chat_model: str = "qwen-plus"
    llm_embedding_model: str = "text-embedding-v3"
    llm_embedding_dimensions: int = 1024
    llm_timeout_seconds: int = 60

    # Hybrid RAG 参数
    rag_chunk_size: int = 500
    rag_chunk_overlap: int = 80
    rag_vector_top_k: int = 8
    rag_fts_top_k: int = 8
    rag_final_top_k: int = 4
    rag_rrf_k: int = 60
    rag_min_vector_similarity: float = 0.58
    rag_min_rrf_score: float = 0.015
    rag_strong_fts_threshold: float = 1.0

    # LangGraph Agent 护栏参数
    agent_max_steps: int = 5
    agent_tool_timeout_seconds: int = 8

    # Redis 记忆治理参数
    memory_window_messages: int = 6
    memory_summary_trigger_messages: int = 10
    memory_ttl_hours: int = 24
    memory_max_summary_chars: int = 800


settings = Settings()
