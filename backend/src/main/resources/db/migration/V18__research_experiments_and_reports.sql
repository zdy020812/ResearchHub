-- M7：实验可保留多个不可变修订，报告复用现有任务中心与引用表。
CREATE TABLE research_experiment (
 id CHAR(36) PRIMARY KEY, namespace VARCHAR(120) NOT NULL, owner_id BIGINT NOT NULL,
 title VARCHAR(160) NOT NULL, status VARCHAR(16) NOT NULL, revision BIGINT NOT NULL DEFAULT 1,
 idempotency_key VARCHAR(80) NOT NULL, request_hash CHAR(64) NOT NULL,
 deleted BOOLEAN NOT NULL DEFAULT FALSE,
 created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE KEY uk_research_experiment_request(namespace,owner_id,idempotency_key),
 KEY idx_research_experiment_owner(namespace,owner_id,deleted,updated_at)
);
CREATE TABLE research_experiment_revision (
 experiment_id CHAR(36) NOT NULL, revision BIGINT NOT NULL,
 snapshot JSON NOT NULL, created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY(experiment_id,revision), FOREIGN KEY(experiment_id) REFERENCES research_experiment(id)
);
CREATE TABLE research_report (
 task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 namespace VARCHAR(120) NOT NULL, owner_id BIGINT NOT NULL,
 title VARCHAR(160) NOT NULL, kind VARCHAR(24) NOT NULL,
 body MEDIUMTEXT NULL, revision BIGINT NOT NULL DEFAULT 1,
 reviewed BOOLEAN NOT NULL DEFAULT FALSE,
 updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 KEY idx_research_report_owner(namespace,owner_id,updated_at),
 FOREIGN KEY(task_id) REFERENCES ai_task(id) ON DELETE CASCADE
);
