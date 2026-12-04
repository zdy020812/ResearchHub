CREATE TABLE gpu_server (
 namespace VARCHAR(120) NOT NULL, id VARCHAR(80) NOT NULL, name VARCHAR(100) NOT NULL,
 source VARCHAR(8) NOT NULL, enabled BOOLEAN NOT NULL DEFAULT TRUE,
 scenario VARCHAR(24) NOT NULL DEFAULT 'NORMAL', generation BIGINT NOT NULL DEFAULT 1,
 scenario_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6), last_sample_at DATETIME(6) NULL,
 PRIMARY KEY(namespace,id), CHECK(source IN ('REAL','MOCK'))
);
CREATE TABLE gpu_device (
 id CHAR(36) PRIMARY KEY, namespace VARCHAR(120) NOT NULL, server_id VARCHAR(80) NOT NULL,
 gpu_uuid VARCHAR(100) NOT NULL, gpu_index INT NOT NULL, model VARCHAR(120) NOT NULL,
 memory_total_mib INT NOT NULL, enabled BOOLEAN NOT NULL DEFAULT TRUE,
 UNIQUE KEY uk_gpu_device(namespace,server_id,gpu_uuid), KEY idx_gpu_devices(namespace,server_id)
);
ALTER TABLE gpu_telemetry ADD power_w DOUBLE NULL, ADD fan_percent INT NULL;
CREATE TABLE gpu_sample (
 namespace VARCHAR(120) NOT NULL, device_id CHAR(36) NOT NULL, collected_at DATETIME(6) NOT NULL,
 memory_used_mib INT NOT NULL, utilization_percent INT NOT NULL, temperature_c INT NULL,
 power_w DOUBLE NULL, fan_percent INT NULL,
 PRIMARY KEY(namespace,device_id,collected_at)
);
CREATE TABLE gpu_slot (
 id CHAR(36) PRIMARY KEY, namespace VARCHAR(120) NOT NULL, device_id CHAR(36) NOT NULL,
 start_at DATETIME(6) NOT NULL, end_at DATETIME(6) NOT NULL,
 status VARCHAR(12) NOT NULL DEFAULT 'OPEN', booking_id CHAR(36) NULL,
 UNIQUE KEY uk_gpu_slot(namespace,device_id,start_at), KEY idx_gpu_slots(namespace,start_at)
);
CREATE TABLE gpu_reservation (
 id CHAR(36) PRIMARY KEY, namespace VARCHAR(120) NOT NULL, user_id BIGINT NOT NULL,
 slot_id CHAR(36) NOT NULL, start_at DATETIME(6) NOT NULL, end_at DATETIME(6) NOT NULL,
 idempotency_key VARCHAR(100) NOT NULL, status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
 reason VARCHAR(160) NOT NULL DEFAULT '', usage_status VARCHAR(16) NOT NULL DEFAULT 'NOT_STARTED',
 cancel_reason VARCHAR(160) NOT NULL DEFAULT '', created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
 UNIQUE KEY uk_gpu_idem(namespace,user_id,idempotency_key), KEY idx_gpu_pending(namespace,status,created_at),
 KEY idx_gpu_my(namespace,user_id,start_at)
);
CREATE TABLE gpu_user_claim (
 namespace VARCHAR(120) NOT NULL,user_id BIGINT NOT NULL,start_at DATETIME(6) NOT NULL,
 reservation_id CHAR(36) NOT NULL, PRIMARY KEY(namespace,user_id,start_at)
);
CREATE TABLE gpu_outbox (
 reservation_id CHAR(36) PRIMARY KEY, namespace VARCHAR(120) NOT NULL,
 status VARCHAR(8) NOT NULL DEFAULT 'PENDING', created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);
CREATE TABLE gpu_runtime (
 namespace VARCHAR(120) PRIMARY KEY,epoch CHAR(36) NOT NULL
);
