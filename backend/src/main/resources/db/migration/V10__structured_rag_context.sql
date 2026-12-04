-- 检索小片段，生成时读取其完整父级上下文；原文始终由 SQL 权限及有效代次保护。
CREATE TABLE document_section (
 id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 document_id BIGINT NOT NULL, revision BIGINT NOT NULL,
 generation CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 ordinal INT NOT NULL, page INT NULL, heading VARCHAR(240) NOT NULL, anchor VARCHAR(240) NOT NULL DEFAULT '',
 content MEDIUMTEXT NOT NULL,
 FOREIGN KEY(document_id) REFERENCES document(id) ON DELETE CASCADE,
 UNIQUE KEY uk_section_position(document_id,generation,ordinal)
);
ALTER TABLE document_chunk ADD parent_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
 ADD KEY idx_chunk_parent(parent_id);
ALTER TABLE document_index ADD diagnostics_json JSON NULL;
ALTER TABLE ai_task ADD retrieval_json JSON NULL;
