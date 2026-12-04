-- M4：密钥只保存 AES-GCM 密文；任务、文档索引版本及引用保留可核对的事实。
CREATE TABLE ai_model_profile (
 id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 name VARCHAR(80) NOT NULL, kind VARCHAR(16) NOT NULL, provider VARCHAR(32) NOT NULL,
 base_url VARCHAR(300) NOT NULL, model VARCHAR(160) NOT NULL,
 secret_cipher TEXT NULL, secret_hint VARCHAR(24) NOT NULL DEFAULT '',
 max_tokens INT NOT NULL DEFAULT 1536, revision BIGINT NOT NULL DEFAULT 1,
 created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
 CHECK(kind IN ('CHAT','EMBEDDING'))
);
CREATE TABLE ai_model_selection (
 kind VARCHAR(16) PRIMARY KEY, profile_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
 FOREIGN KEY(profile_id) REFERENCES ai_model_profile(id) ON DELETE SET NULL
);
INSERT INTO ai_model_profile(id,name,kind,provider,base_url,model,max_tokens)
VALUES('00000000-0000-4000-8000-000000000001','本地多语言 Embedding','EMBEDDING','LOCAL','','sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2',512);
INSERT INTO ai_model_selection(kind,profile_id) VALUES('CHAT',NULL),('EMBEDDING','00000000-0000-4000-8000-000000000001');
ALTER TABLE ai_task ADD task_type VARCHAR(24) NOT NULL DEFAULT 'MOCK', ADD work_json JSON NULL;
CREATE TABLE document_index (
 document_id BIGINT PRIMARY KEY, revision BIGINT NOT NULL, generation CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 state VARCHAR(24) NOT NULL, embedding_json JSON NOT NULL, chunk_count INT NOT NULL DEFAULT 0,
 error_code VARCHAR(40) NULL, updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
 FOREIGN KEY(document_id) REFERENCES document(id), FOREIGN KEY(task_id) REFERENCES ai_task(id) ON DELETE CASCADE
);
CREATE TABLE document_chunk (
 id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY, document_id BIGINT NOT NULL,
 revision BIGINT NOT NULL, generation CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 ordinal INT NOT NULL, page INT NULL, section VARCHAR(240) NOT NULL, anchor VARCHAR(240) NOT NULL DEFAULT '',
 content TEXT NOT NULL, FOREIGN KEY(document_id) REFERENCES document(id),
 UNIQUE KEY uk_chunk_position(document_id,generation,ordinal), KEY idx_chunk_version(document_id,revision,generation)
);
CREATE TABLE ai_task_citation (
 task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, code VARCHAR(8) NOT NULL,
 chunk_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 FOREIGN KEY(task_id) REFERENCES ai_task(id) ON DELETE CASCADE, PRIMARY KEY(task_id,code)
);
CREATE TABLE ai_model_usage (
 task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, attempt INT NOT NULL,
 profile_id VARCHAR(36) NOT NULL, reserved_tokens INT NOT NULL,
 input_tokens INT NULL, output_tokens INT NULL, started_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 FOREIGN KEY(task_id) REFERENCES ai_task(id) ON DELETE CASCADE, PRIMARY KEY(task_id,attempt)
);
CREATE TABLE ai_conversation (
 id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY, owner_id BIGINT NOT NULL,
 title VARCHAR(120) NOT NULL, deleted BOOLEAN NOT NULL DEFAULT FALSE, created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
 FOREIGN KEY(owner_id) REFERENCES app_user(id) ON DELETE CASCADE, KEY idx_conversation_owner(owner_id,updated_at)
);
CREATE TABLE ai_chat_turn (
 id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 conversation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
 question VARCHAR(4000) NOT NULL, created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 FOREIGN KEY(conversation_id) REFERENCES ai_conversation(id) ON DELETE CASCADE,
 FOREIGN KEY(task_id) REFERENCES ai_task(id) ON DELETE CASCADE
);
CREATE TABLE vector_cleanup (
 id BIGINT PRIMARY KEY AUTO_INCREMENT, document_id BIGINT NOT NULL, generation VARCHAR(36) NOT NULL,
 created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6), next_retry_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6), KEY idx_vector_cleanup(next_retry_at)
);
