from functools import lru_cache

from pydantic import SecretStr, field_validator, model_validator
from pydantic_settings import BaseSettings

MIN_INTERNAL_TOKEN_BYTES = 32
EMBEDDING_SPECIAL_TOKEN_OVERHEAD = 2
APPROVED_MAX_CONTENT_TOKENS = 240
APPROVED_EMBEDDING_DIMENSION = 384
APPROVED_MAX_SEQ_TOKENS = 256


class Settings(BaseSettings):
    db_host: str = "localhost"
    db_port: int = 5432
    db_name: str = "documind"
    db_user: str = "documind_ai"
    db_password: SecretStr
    db_connect_timeout: int = 3
    internal_service_token: SecretStr
    log_level: str = "INFO"

    # Stage 4C embedding, deadline, concurrency, and persistence settings
    embedding_model_name: str = "sentence-transformers/all-MiniLM-L6-v2"
    embedding_dimension: int = APPROVED_EMBEDDING_DIMENSION
    embedding_batch_size: int = 32
    embedding_max_content_tokens: int = APPROVED_MAX_CONTENT_TOKENS
    embedding_max_seq_tokens: int = APPROVED_MAX_SEQ_TOKENS
    embedding_local_files_only: bool = False
    processing_deadline_seconds: int = 300
    commit_deadline_reserve_seconds: int = 10
    max_concurrent_jobs: int = 1
    db_statement_timeout_ms: int = 30_000
    db_lock_timeout_ms: int = 5_000
    db_insert_batch_size: int = 100
    disconnect_poll_interval_seconds: float = 0.25

    @field_validator("internal_service_token")
    @classmethod
    def validate_internal_token(cls, value: SecretStr) -> SecretStr:
        raw = value.get_secret_value()
        if len(raw.encode("utf-8")) < MIN_INTERNAL_TOKEN_BYTES:
            raise ValueError(
                f"internal_service_token must be at least {MIN_INTERNAL_TOKEN_BYTES} bytes."
            )
        return value

    @field_validator("embedding_model_name")
    @classmethod
    def validate_embedding_model_name(cls, value: str) -> str:
        cleaned = value.strip()
        if not cleaned:
            raise ValueError("embedding_model_name must not be blank.")
        return cleaned

    @field_validator("embedding_dimension")
    @classmethod
    def validate_embedding_dimension(cls, value: int) -> int:
        if value != APPROVED_EMBEDDING_DIMENSION:
            raise ValueError(f"embedding_dimension must equal {APPROVED_EMBEDDING_DIMENSION}.")
        return value

    @field_validator("embedding_batch_size")
    @classmethod
    def validate_embedding_batch_size(cls, value: int) -> int:
        if not (1 <= value <= 128):
            raise ValueError("embedding_batch_size must be between 1 and 128.")
        return value

    @field_validator("embedding_max_content_tokens")
    @classmethod
    def validate_embedding_max_content_tokens(cls, value: int) -> int:
        if not (1 <= value <= APPROVED_MAX_CONTENT_TOKENS):
            raise ValueError(
                f"embedding_max_content_tokens must be between 1 and {APPROVED_MAX_CONTENT_TOKENS}."
            )
        return value

    @field_validator("embedding_max_seq_tokens")
    @classmethod
    def validate_embedding_max_seq_tokens(cls, value: int) -> int:
        if value != APPROVED_MAX_SEQ_TOKENS:
            raise ValueError(f"embedding_max_seq_tokens must equal {APPROVED_MAX_SEQ_TOKENS}.")
        return value

    @field_validator("processing_deadline_seconds")
    @classmethod
    def validate_processing_deadline_seconds(cls, value: int) -> int:
        if value < 10:
            raise ValueError("processing_deadline_seconds must be at least 10.")
        return value

    @field_validator("commit_deadline_reserve_seconds")
    @classmethod
    def validate_commit_deadline_reserve_seconds(cls, value: int) -> int:
        if value < 0:
            raise ValueError("commit_deadline_reserve_seconds must not be negative.")
        return value

    @field_validator("max_concurrent_jobs")
    @classmethod
    def validate_max_concurrent_jobs(cls, value: int) -> int:
        if value < 1:
            raise ValueError("max_concurrent_jobs must be at least 1.")
        return value

    @field_validator("db_statement_timeout_ms")
    @classmethod
    def validate_db_statement_timeout_ms(cls, value: int) -> int:
        if value < 1_000:
            raise ValueError("db_statement_timeout_ms must be at least 1000.")
        return value

    @field_validator("db_lock_timeout_ms")
    @classmethod
    def validate_db_lock_timeout_ms(cls, value: int) -> int:
        if value < 500:
            raise ValueError("db_lock_timeout_ms must be at least 500.")
        return value

    @field_validator("db_insert_batch_size")
    @classmethod
    def validate_db_insert_batch_size(cls, value: int) -> int:
        if not (1 <= value <= 500):
            raise ValueError("db_insert_batch_size must be between 1 and 500.")
        return value

    @field_validator("disconnect_poll_interval_seconds")
    @classmethod
    def validate_disconnect_poll_interval_seconds(cls, value: float) -> float:
        if not (0.05 <= value <= 2.0):
            raise ValueError("disconnect_poll_interval_seconds must be between 0.05 and 2.0.")
        return value

    @model_validator(mode="after")
    def validate_token_and_deadline_invariants(self) -> "Settings":
        if self.embedding_max_content_tokens + EMBEDDING_SPECIAL_TOKEN_OVERHEAD > self.embedding_max_seq_tokens:
            raise ValueError(
                "embedding_max_content_tokens plus special tokens exceeds embedding_max_seq_tokens."
            )
        if self.commit_deadline_reserve_seconds >= self.processing_deadline_seconds:
            raise ValueError(
                "commit_deadline_reserve_seconds must be less than processing_deadline_seconds."
            )
        return self


@lru_cache
def get_settings() -> Settings:
    return Settings()
