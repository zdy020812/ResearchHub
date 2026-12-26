ALTER TABLE im_voice_signal DROP CHECK im_voice_signal_chk_1,
 ADD CONSTRAINT chk_voice_signal_kind CHECK(kind IN ('OFFER','ANSWER','ICE','RECORD'));

CREATE TABLE im_recording_part (
 owner_id BIGINT NOT NULL,
 conversation_id BIGINT NOT NULL,
 upload_id CHAR(36) NOT NULL,
 part_no INT NOT NULL,
 content MEDIUMBLOB NOT NULL,
 message_id BIGINT NULL,
 created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
 PRIMARY KEY(owner_id,conversation_id,upload_id,part_no),
 INDEX(message_id),
 FOREIGN KEY(message_id) REFERENCES im_message(id) ON DELETE CASCADE
);
