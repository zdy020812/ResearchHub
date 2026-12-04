CREATE TABLE gpu_telemetry (
 namespace VARCHAR(120) NOT NULL,
 server_id VARCHAR(80) NOT NULL,
 gpu_uuid VARCHAR(100) NOT NULL,
 gpu_index INT NOT NULL,
 model VARCHAR(120) NOT NULL,
 memory_total_mib INT NOT NULL,
 memory_used_mib INT NOT NULL,
 utilization_percent INT NOT NULL,
 temperature_c INT NULL,
 collected_at DATETIME(6) NOT NULL,
 received_at DATETIME(6) NOT NULL,
 PRIMARY KEY(namespace, server_id, gpu_uuid),
 KEY idx_gpu_telemetry_received(namespace, received_at)
);
