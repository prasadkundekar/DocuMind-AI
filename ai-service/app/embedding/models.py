import math
from dataclasses import dataclass
from typing import Any

import numpy as np

from app.chunking.models import ChunkRecord

NORM_MIN = 0.99
NORM_MAX = 1.01


@dataclass(frozen=True, slots=True)
class EmbeddedChunk:
    chunk: ChunkRecord
    vector: np.ndarray


def validate_embedding_matrix(
    raw: Any,
    *,
    expected_count: int,
    expected_dimension: int = 384,
    norm_min: float = NORM_MIN,
    norm_max: float = NORM_MAX,
) -> np.ndarray:
    """
    Validates embedding output shape, finiteness, and cosine-ready unit L2 norm.
    Returns a contiguous float32 ndarray of shape (expected_count, expected_dimension).
    """
    if expected_count <= 0:
        raise ValueError("expected_count must be positive.")

    matrix = np.asarray(raw, dtype=np.float32)
    if matrix.ndim != 2:
        raise ValueError(f"Expected 2D embedding array, got {matrix.ndim}D.")
    if matrix.shape != (expected_count, expected_dimension):
        raise ValueError(
            f"Expected embedding shape ({expected_count}, {expected_dimension}), got {matrix.shape}."
        )
    if not np.all(np.isfinite(matrix)):
        raise ValueError("Embedding matrix contains non-finite values (NaN or Inf).")

    norms = np.linalg.norm(matrix, axis=1)
    if not np.all((norms >= norm_min) & (norms <= norm_max)):
        raise ValueError("One or more embedding vectors are not unit-normalized.")

    return np.ascontiguousarray(matrix, dtype=np.float32)


def format_pgvector_literal(vector: Any, *, expected_dimension: int = 384) -> str:
    """Formats a single validated finite vector as a canonical pgvector text literal."""
    arr = np.asarray(vector, dtype=np.float32)
    if arr.ndim != 1 or arr.shape[0] != expected_dimension:
        raise ValueError(
            f"Expected 1D vector of length {expected_dimension}, got shape {arr.shape}."
        )

    formatted: list[str] = []
    for raw_val in arr.tolist():
        val = float(raw_val)
        if not math.isfinite(val):
            raise ValueError("Vector contains non-finite value.")
        formatted.append(f"{val:.9g}")

    return "[" + ",".join(formatted) + "]"

