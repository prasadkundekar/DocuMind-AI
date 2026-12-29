import logging

import psycopg

from app.config import Settings

logger = logging.getLogger(__name__)

_CHECK = """
SELECT EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'vector')
   AND EXISTS (SELECT 1 FROM ai.system_metadata WHERE key = 'foundation')
"""


def open_db_connection(settings: Settings) -> psycopg.Connection:
    """
    Opens a short-lived, non-autocommit psycopg connection for documind_ai.
    Callers MUST use this inside a context manager and only while holding a
    concurrency-gate slot so active processing connections stay bounded by
    settings.max_concurrent_jobs.
    """
    return psycopg.connect(
        host=settings.db_host,
        port=settings.db_port,
        dbname=settings.db_name,
        user=settings.db_user,
        password=settings.db_password.get_secret_value(),
        connect_timeout=settings.db_connect_timeout,
        autocommit=False,
        application_name="documind-ai",
    )


def database_is_ready(settings: Settings) -> bool:
    """True only if we can connect, pgvector is installed and migrations have run."""
    try:
        with psycopg.connect(
            host=settings.db_host,
            port=settings.db_port,
            dbname=settings.db_name,
            user=settings.db_user,
            password=settings.db_password.get_secret_value(),
            connect_timeout=settings.db_connect_timeout,
        ) as connection:
            row = connection.execute(_CHECK).fetchone()
            return bool(row and row[0])
    except psycopg.Error:
        logger.warning("database readiness check failed", exc_info=True)
        return False
