-- Existing documents retain legacy provenance until explicitly reprocessed.
ALTER TABLE documents ADD COLUMN chunking_version VARCHAR(100) NOT NULL DEFAULT 'legacy-v1';
