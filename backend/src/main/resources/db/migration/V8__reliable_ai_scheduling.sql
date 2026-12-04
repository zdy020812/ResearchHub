-- M3b：MySQL 保存意图、投递计划、运行租约和可回放事件；旧迁移保持不变。
ALTER TABLE ai_task DROP CHECK chk_ai_task_status, DROP CHECK chk_ai_task_scenario,
 MODIFY mock_scenario VARCHAR(32) NOT NULL,
 ADD queue_namespace VARCHAR(160) NOT NULL DEFAULT 'researchhub:',
 ADD admitted BOOLEAN NOT NULL DEFAULT TRUE,
 ADD max_attempts INT NOT NULL DEFAULT 3,
 ADD dispatch_version BIGINT NOT NULL DEFAULT 1,
 ADD lease_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
 ADD lease_until DATETIME(6) NULL,
 ADD next_retry_at DATETIME(6) NULL,
 ADD last_message_id VARCHAR(32) NULL,
 ADD last_dispatched_at DATETIME(6) NULL,
 ADD last_callback_seq BIGINT NOT NULL DEFAULT 0,
 ADD event_seq BIGINT NOT NULL DEFAULT 0,
 ADD output MEDIUMTEXT NULL,
 ADD KEY idx_ai_dispatch(queue_namespace,status,next_retry_at),
 ADD CONSTRAINT chk_ai_task_status CHECK(status IN ('CREATED','QUEUED','RUNNING','CANCEL_REQUESTED','RETRY_WAIT','SUCCEEDED','FAILED','CANCELLED')),
 ADD CONSTRAINT chk_ai_task_scenario CHECK(mock_scenario IN ('SUCCESS','FAIL','FAIL_ONCE','RETRY_EXHAUSTION'));
UPDATE ai_task SET status='RETRY_WAIT',step='RECOVERING',next_retry_at=UTC_TIMESTAMP(6),
 run_version=run_version+1,worker_id=NULL WHERE status='RUNNING';
UPDATE ai_task SET status='CANCELLED',step='CANCELLED',finished_at=UTC_TIMESTAMP(6) WHERE status='CANCEL_REQUESTED';
CREATE TABLE ai_runtime (
 namespace VARCHAR(160) PRIMARY KEY, epoch CHAR(36) CHARACTER SET ascii NOT NULL,
 recovery_count BIGINT NOT NULL DEFAULT 0, recovered_at DATETIME(6) NULL
);
CREATE TABLE ai_user_quota (
 user_id BIGINT PRIMARY KEY, daily_limit INT NOT NULL, concurrency_limit INT NOT NULL,
 updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
 FOREIGN KEY(user_id) REFERENCES app_user(id) ON DELETE CASCADE,
 CHECK(daily_limit BETWEEN 0 AND 1000), CHECK(concurrency_limit BETWEEN 1 AND 100)
);
CREATE TABLE ai_outbox (
 id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 namespace VARCHAR(160) NOT NULL, task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 kind VARCHAR(16) NOT NULL, attempt INT NOT NULL, dispatch_version BIGINT NOT NULL,
 event_seq BIGINT NOT NULL DEFAULT 0, status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
 tries INT NOT NULL DEFAULT 0, next_retry_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 published_at DATETIME(6) NULL, last_error VARCHAR(40) NULL,
 created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 FOREIGN KEY(task_id) REFERENCES ai_task(id) ON DELETE CASCADE,
 KEY idx_outbox_due(namespace,status,next_retry_at)
);
CREATE TABLE ai_task_event (
 task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, seq BIGINT NOT NULL,
 type VARCHAR(24) NOT NULL, payload JSON NOT NULL,
 created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY(task_id,seq), FOREIGN KEY(task_id) REFERENCES ai_task(id) ON DELETE CASCADE
);
CREATE TABLE ai_task_attempt (
 task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, attempt INT NOT NULL,
 run_version BIGINT NOT NULL, worker_id VARCHAR(120) NOT NULL, status VARCHAR(24) NOT NULL,
 error_code VARCHAR(40) NULL, started_at DATETIME(6) NOT NULL, finished_at DATETIME(6) NULL,
 PRIMARY KEY(task_id,attempt), FOREIGN KEY(task_id) REFERENCES ai_task(id) ON DELETE CASCADE
);
CREATE TABLE ai_task_step (
 task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, step_key VARCHAR(40) NOT NULL,
 attempt INT NOT NULL, progress INT NOT NULL, checkpoint VARCHAR(500) NOT NULL,
 updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
 PRIMARY KEY(task_id,step_key), FOREIGN KEY(task_id) REFERENCES ai_task(id) ON DELETE CASCADE
);
CREATE TABLE ai_dead_message (
 namespace VARCHAR(160) NOT NULL, message_id VARCHAR(32) NOT NULL, reason VARCHAR(40) NOT NULL,
 created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6), PRIMARY KEY(namespace,message_id)
);
