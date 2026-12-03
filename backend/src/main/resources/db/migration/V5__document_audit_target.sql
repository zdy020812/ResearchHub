ALTER TABLE audit_log ADD COLUMN document_id BIGINT NULL, ADD KEY idx_audit_document(document_id,created_at);
