-- M3a：单 Redis 教学版；输入/结果只存 MySQL，Stream 仅保存任务标识。
CREATE TABLE ai_task (
 id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 user_id BIGINT NOT NULL,
 idempotency_key VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 request_hash CHAR(64) CHARACTER SET ascii NOT NULL,
 title VARCHAR(120) NOT NULL,
 prompt TEXT NOT NULL,
 mock_scenario VARCHAR(16) NOT NULL,
 duration_seconds INT NOT NULL,
 quota_day DATE NOT NULL,
 status VARCHAR(24) NOT NULL,
 progress INT NOT NULL DEFAULT 0,
 step VARCHAR(40) NOT NULL DEFAULT 'QUEUED',
 attempt INT NOT NULL DEFAULT 1,
 run_version BIGINT NOT NULL DEFAULT 0,
 worker_id VARCHAR(120) NULL,
 result MEDIUMTEXT NULL,
 error_code VARCHAR(40) NULL,
 created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 started_at DATETIME(6) NULL,
 finished_at DATETIME(6) NULL,
 updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
 UNIQUE KEY uk_ai_task_intent(user_id,idempotency_key),
 KEY idx_ai_task_owner(user_id,created_at,id),
 KEY idx_ai_task_status(status,created_at,id),
 FOREIGN KEY(user_id) REFERENCES app_user(id),
 CONSTRAINT chk_ai_task_status CHECK(status IN ('QUEUED','RUNNING','CANCEL_REQUESTED','SUCCEEDED','FAILED','CANCELLED')),
 CONSTRAINT chk_ai_task_progress CHECK(progress BETWEEN 0 AND 100),
 CONSTRAINT chk_ai_task_scenario CHECK(mock_scenario IN ('SUCCESS','FAIL')),
 CONSTRAINT chk_ai_task_duration CHECK(duration_seconds BETWEEN 1 AND 30)
);
-- 当天首次受理时固定默认额度，修改默认配置从下一个额度日生效。
CREATE TABLE ai_quota_day (
 user_id BIGINT NOT NULL,
 quota_day DATE NOT NULL,
 daily_limit INT NOT NULL,
 PRIMARY KEY(user_id,quota_day),
 FOREIGN KEY(user_id) REFERENCES app_user(id)
);
CREATE TABLE quota_ledger (
 task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 user_id BIGINT NOT NULL,
 quota_type VARCHAR(24) NOT NULL,
 operation VARCHAR(16) NOT NULL,
 amount INT NOT NULL,
 day DATE NOT NULL,
 created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY(task_id,quota_type,operation),
 KEY idx_quota_owner_day(user_id,day),
 FOREIGN KEY(task_id) REFERENCES ai_task(id),
 FOREIGN KEY(user_id) REFERENCES app_user(id)
);
ALTER TABLE audit_log ADD COLUMN task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
 ADD KEY idx_audit_task(task_id,created_at);
