-- An older backend can still write chunks after V10, but does not know its
-- provenance column. Reset on every insert; the current backend explicitly
-- records its version after inserting the replacement in the same transaction.
ALTER TABLE processing_jobs ADD COLUMN restore_completed BOOLEAN NOT NULL DEFAULT false;

CREATE FUNCTION reset_chunking_version_on_chunk_insert() RETURNS trigger AS $$
BEGIN
  UPDATE documents SET chunking_version = 'legacy-v1' WHERE document_id = NEW.document_id;
  RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER document_chunk_insert_resets_version
AFTER INSERT ON document_chunks
FOR EACH ROW EXECUTE FUNCTION reset_chunking_version_on_chunk_insert();
