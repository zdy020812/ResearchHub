CREATE TABLE gpu_reservation_slot (
 namespace VARCHAR(120) NOT NULL,
 reservation_id CHAR(36) NOT NULL,
 slot_id CHAR(36) NOT NULL,
 PRIMARY KEY(reservation_id,slot_id),
 KEY idx_gpu_reservation_slot(namespace,slot_id)
);
INSERT INTO gpu_reservation_slot(namespace,reservation_id,slot_id)
 SELECT namespace,id,slot_id FROM gpu_reservation;
ALTER TABLE gpu_reservation ADD purpose VARCHAR(120) NOT NULL DEFAULT '', ADD finished_at DATETIME(6) NULL;
