-- Retain the original daily check-in facts; do not invent locations or check-out times.
ALTER TABLE community_checkin ADD source VARCHAR(16) NOT NULL DEFAULT 'LEGACY';

CREATE TABLE attendance_state (
 namespace VARCHAR(120) NOT NULL,
 user_id BIGINT NOT NULL,
 version BIGINT NOT NULL DEFAULT 0,
 PRIMARY KEY(namespace,user_id)
);

CREATE TABLE attendance_session (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 namespace VARCHAR(120) NOT NULL,
 user_id BIGINT NOT NULL,
 check_in_at DATETIME(6) NOT NULL,
 check_out_at DATETIME(6) NULL,
 active_user_id BIGINT GENERATED ALWAYS AS (CASE WHEN check_out_at IS NULL THEN user_id ELSE NULL END) STORED,
 UNIQUE KEY uk_attendance_active(namespace,active_user_id),
 KEY idx_attendance_member(namespace,user_id,check_in_at,id)
);

CREATE TABLE attendance_event (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 namespace VARCHAR(120) NOT NULL,
 user_id BIGINT NOT NULL,
 session_id BIGINT NOT NULL,
 action VARCHAR(3) NOT NULL,
 occurred_at DATETIME(6) NOT NULL,
 location_status VARCHAR(16) NOT NULL,
 latitude DECIMAL(10,7) NULL,
 longitude DECIMAL(10,7) NULL,
 accuracy_m DOUBLE NULL,
 location_at DATETIME(6) NULL,
 failure_code VARCHAR(32) NOT NULL DEFAULT '',
 failure_reason VARCHAR(160) NOT NULL DEFAULT '',
 idempotency_key VARCHAR(80) NOT NULL,
 request_hash CHAR(64) NOT NULL,
 UNIQUE KEY uk_attendance_request(namespace,user_id,idempotency_key),
 UNIQUE KEY uk_attendance_action(namespace,session_id,action),
 KEY idx_attendance_event_member(namespace,user_id,occurred_at,id)
);
