CREATE TABLE document (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 owner_id BIGINT NOT NULL,
 visibility VARCHAR(10) NOT NULL,
 status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
 title VARCHAR(200) NOT NULL,
 authors VARCHAR(300) NOT NULL DEFAULT '',
 publication_year SMALLINT NULL,
 description VARCHAR(2000) NOT NULL DEFAULT '',
 tags JSON NOT NULL,
 sha256 CHAR(64) NOT NULL,
 revision BIGINT NOT NULL DEFAULT 1,
 created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
 active_hash CHAR(64) GENERATED ALWAYS AS (CASE WHEN status <> 'DELETED' THEN sha256 ELSE NULL END) STORED,
 UNIQUE KEY uk_document_hash(owner_id,visibility,active_hash),
 KEY idx_document_owner(owner_id,visibility,status,id),
 KEY idx_document_public(visibility,status,id),
 CONSTRAINT chk_document_visibility CHECK(visibility IN ('PRIVATE','PUBLIC')),
 CONSTRAINT chk_document_status CHECK(status IN ('ACTIVE','UNPUBLISHED','DELETED')),
 FOREIGN KEY(owner_id) REFERENCES app_user(id)
);
CREATE TABLE document_version (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 document_id BIGINT NOT NULL,
 version INT NOT NULL DEFAULT 1,
 object_key VARCHAR(100) NOT NULL,
 original_name VARCHAR(255) NOT NULL,
 format VARCHAR(10) NOT NULL,
 size_bytes BIGINT NOT NULL,
 page_count INT NULL,
 created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE KEY uk_document_version(document_id,version),
 FOREIGN KEY(document_id) REFERENCES document(id)
);
CREATE TABLE document_favorite (
 user_id BIGINT NOT NULL,
 document_id BIGINT NOT NULL,
 created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY(user_id,document_id),
 FOREIGN KEY(user_id) REFERENCES app_user(id),
 FOREIGN KEY(document_id) REFERENCES document(id)
);
-- 与文档变更同事务记录；提交后执行缓存删除，失败保留任务重试。
CREATE TABLE document_cache_eviction (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 document_id BIGINT NOT NULL,
 revision BIGINT NOT NULL,
 attempts INT NOT NULL DEFAULT 0,
 created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);
-- 逻辑删除先撤销访问权，文件清理由提交后的任务重试。
CREATE TABLE document_file_cleanup (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 object_key VARCHAR(100) NOT NULL,
 attempts INT NOT NULL DEFAULT 0,
 created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);
