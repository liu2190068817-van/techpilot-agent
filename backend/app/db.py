from contextlib import contextmanager
from typing import Iterator

import psycopg
from psycopg.rows import dict_row
from psycopg_pool import ConnectionPool
import redis

from app.config import settings

_pool: ConnectionPool | None = None
_redis_client: redis.Redis | None = None


def get_pool() -> ConnectionPool:
    global _pool
    if _pool is None:
        _pool = ConnectionPool(
            conninfo=settings.techpilot_db_url,
            min_size=2,
            max_size=16,
            kwargs={"row_factory": dict_row, "autocommit": True},
        )
    return _pool


@contextmanager
def get_conn() -> Iterator[psycopg.Connection]:
    with get_pool().connection() as conn:
        yield conn


def get_redis() -> redis.Redis:
    global _redis_client
    if _redis_client is None:
        _redis_client = redis.Redis(
            host=settings.redis_host,
            port=settings.redis_port,
            password=settings.redis_password or None,
            decode_responses=True,
            socket_connect_timeout=3,
            socket_timeout=3,
        )
    return _redis_client


def close_resources() -> None:
    global _pool, _redis_client
    if _pool is not None:
        _pool.close()
        _pool = None
    if _redis_client is not None:
        _redis_client.close()
        _redis_client = None
