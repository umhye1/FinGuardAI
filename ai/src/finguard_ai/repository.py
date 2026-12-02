import hashlib
import json
from dataclasses import dataclass, field

from psycopg.rows import dict_row
from psycopg_pool import ConnectionPool

from finguard_ai.errors import StaleDocument


@dataclass(frozen=True)
class Chunk:
    chunk_id: int
    document_id: int
    title: str
    content: str
    score: float = 0
    metadata: dict = field(default_factory=dict)
    chunking_version: str = "legacy-v1"

    @property
    def content_hash(self):
        return hashlib.sha256(self.content.encode()).hexdigest()


class CorpusRepository:
    def __init__(self, pool: ConnectionPool):
        self.pool = pool

    def ready(self):
        with self.pool.connection() as conn:
            conn.execute("SELECT chunk_id FROM document_embeddings LIMIT 0")

    def document_chunks(self, document_id: int) -> list[Chunk]:
        with self.pool.connection() as conn:
            rows = conn.execute(
                """
                SELECT c.chunk_id, d.document_id, d.title, c.content, d.chunking_version, COALESCE(d.evidence_metadata::jsonb, '{}'::jsonb) AS metadata
                FROM document_chunks c JOIN documents d USING(document_id)
                WHERE d.document_id = %s AND d.status = 'COMPLETED'
                ORDER BY c.chunk_index
            """,
                (document_id,),
            ).fetchall()
        return [Chunk(**r) for r in rows]

    def policy_candidates(self, topics, vector, model, question, min_score):
        from finguard_ai.evidence import hybrid_rank

        with self.pool.connection() as conn:
            rows = conn.execute(
                """
                SELECT c.chunk_id, d.document_id, d.title, c.content,
                       d.evidence_metadata::jsonb AS metadata,
                       CASE WHEN e.content_hash = encode(sha256(convert_to(c.content, 'UTF8')), 'hex')
                            THEN 1 - (e.embedding <=> %s::vector) ELSE -2 END AS vector_score
                FROM document_chunks c JOIN documents d USING(document_id)
                LEFT JOIN document_embeddings e ON e.chunk_id = c.chunk_id AND e.embedding_model = %s
                WHERE d.status = 'COMPLETED' AND d.evidence_metadata IS NOT NULL
                  AND ((d.evidence_metadata::jsonb->'topics') ?| %s::text[]
                       OR (%s AND d.evidence_metadata::jsonb->>'family' = 'integrated-reporting'))
                ORDER BY c.chunk_id LIMIT 201
            """,
                (json.dumps(vector) if vector else None, model, sorted(topics - {"reporting"}), "reporting" in topics),
            ).fetchall()
        scores = {}
        for r in rows:
            score = r.pop("vector_score")
            scores[r["chunk_id"]] = score if score is not None else -2
        return hybrid_rank([Chunk(**r) for r in rows], scores, question, min_score)

    def has_embeddings(self, model: str) -> bool:
        with self.pool.connection() as conn:
            return bool(
                conn.execute(
                    """
                SELECT 1 FROM document_embeddings e
                JOIN document_chunks c USING(chunk_id) JOIN documents d USING(document_id)
                WHERE d.status = 'COMPLETED' AND e.embedding_model = %s
                  AND e.content_hash = encode(sha256(convert_to(c.content, 'UTF8')), 'hex') LIMIT 1
            """,
                    (model,),
                ).fetchone()
            )

    def publish(self, document_id: int, snapshot: list[Chunk], vectors: list[list[float]], model: str):
        if not snapshot or len(snapshot) != len(vectors):
            raise ValueError("Invalid index snapshot")
        with self.pool.connection() as conn:
            # Serialize with Spring's completion/deletion lock; provider work has already finished.
            self._validate_snapshot(conn, document_id, snapshot)
            for chunk, vector in zip(snapshot, vectors):
                conn.execute(
                    """
                    INSERT INTO document_embeddings (chunk_id, embedding_model, content_hash, embedding)
                    VALUES (%s, %s, %s, %s::vector)
                    ON CONFLICT (chunk_id, embedding_model) DO UPDATE
                    SET content_hash = EXCLUDED.content_hash, embedding = EXCLUDED.embedding, updated_at = now()
                    WHERE document_embeddings.content_hash IS DISTINCT FROM EXCLUDED.content_hash
                       OR document_embeddings.embedding IS DISTINCT FROM EXCLUDED.embedding
                """,
                    (chunk.chunk_id, model, chunk.content_hash, json.dumps(vector, allow_nan=False)),
                )

    def _validate_snapshot(self, conn, document_id: int, snapshot: list[Chunk]):
        if not snapshot or any(c.document_id != document_id for c in snapshot):
            raise ValueError("Invalid document snapshot")
        doc = conn.execute(
            "SELECT status, title, chunking_version, COALESCE(evidence_metadata::jsonb, '{}'::jsonb) AS metadata "
            "FROM documents WHERE document_id = %s FOR UPDATE", (document_id,)
        ).fetchone()
        if not doc or doc["status"] != "COMPLETED":
            raise StaleDocument("Document no longer complete")
        if any(c.title != doc["title"] or c.metadata != doc["metadata"]
               or c.chunking_version != doc["chunking_version"] for c in snapshot):
            raise StaleDocument("Document metadata changed during indexing")
        current = conn.execute(
            "SELECT chunk_id, content FROM document_chunks WHERE document_id = %s ORDER BY chunk_index",
            (document_id,),
        ).fetchall()
        if [(r["chunk_id"], r["content"]) for r in current] != [(c.chunk_id, c.content) for c in snapshot]:
            raise StaleDocument("Document changed during indexing")

    def cached_embeddings(self, document_id: int, profile_hash: str, hashes: list[str]):
        with self.pool.connection() as conn:
            rows = conn.execute(
                "SELECT content_hash, embedding::text AS embedding FROM document_embedding_cache "
                "WHERE document_id = %s AND profile_hash = %s AND content_hash = ANY(%s)",
                (document_id, profile_hash, hashes),
            ).fetchall()
        return {r["content_hash"]: json.loads(r["embedding"]) for r in rows}

    def cache_batch(self, document_id: int, snapshot: list[Chunk], profile_hash: str,
                    entries: dict[str, list[float]]):
        # Durable completed batches, invisible to search until publish() succeeds.
        # The same document lock coordinates with Spring reprocessing and deletion.
        with self.pool.connection() as conn:
            self._validate_snapshot(conn, document_id, snapshot)
            allowed = {c.content_hash for c in snapshot}
            if not entries.keys() <= allowed:
                raise ValueError("Cache entry outside snapshot")
            for content_hash, vector in entries.items():
                conn.execute(
                    "INSERT INTO document_embedding_cache(document_id, profile_hash, content_hash, embedding) "
                    "VALUES (%s, %s, %s, %s::vector) "
                    "ON CONFLICT (document_id, profile_hash, content_hash) DO UPDATE "
                    "SET embedding = EXCLUDED.embedding, created_at = now()",
                    (document_id, profile_hash, content_hash, json.dumps(vector, allow_nan=False)),
                )

    def search(self, vector: list[float], model: str, limit: int, min_score: float) -> list[Chunk]:
        with self.pool.connection() as conn:
            rows = conn.execute(
                """
                SELECT c.chunk_id, d.document_id, d.title, c.content,
                       1 - (e.embedding <=> %s::vector) AS score
                FROM document_embeddings e JOIN document_chunks c USING(chunk_id)
                JOIN documents d USING(document_id)
                WHERE d.status = 'COMPLETED' AND e.embedding_model = %s
                  AND e.content_hash = encode(sha256(convert_to(c.content, 'UTF8')), 'hex')
                  AND 1 - (e.embedding <=> %s::vector) >= %s
                ORDER BY e.embedding <=> %s::vector, c.chunk_id LIMIT %s
            """,
                (json.dumps(vector), model, json.dumps(vector), min_score, json.dumps(vector), limit),
            ).fetchall()
        return [Chunk(**r) for r in rows]


def make_pool(url: str, size: int = 4) -> ConnectionPool:
    return ConnectionPool(
        url,
        min_size=0,
        max_size=size,
        timeout=3,
        max_waiting=16,
        kwargs={
            "row_factory": dict_row,
            "connect_timeout": 3,
            "options": "-c statement_timeout=3000 -c lock_timeout=2000",
        },
        open=False,
    )
