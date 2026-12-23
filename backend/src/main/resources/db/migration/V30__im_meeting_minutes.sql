-- 每次实际通话最多对应一份持续更新的会议纪要，不占用 AI 问答及任务中心的每日额度。
CREATE TABLE im_meeting_minutes (
 call_id BIGINT NOT NULL PRIMARY KEY,
 state VARCHAR(20) NOT NULL,
 active_segment_id BIGINT NULL,
 summary MEDIUMTEXT NULL,
 error_message VARCHAR(500) NULL,
 finalize_after DATETIME(6) NULL,
 processing_at DATETIME(6) NULL,
 updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
 FOREIGN KEY(call_id) REFERENCES im_voice_call(id) ON DELETE CASCADE,
 CHECK(state IN ('RECORDING','PAUSED','FINALIZING','SUMMARIZING','READY','FAILED'))
);

-- 每次开始或继续录制产生独立区间，暂停期间不允许将声音加入会议纪要。
CREATE TABLE im_meeting_segment (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 call_id BIGINT NOT NULL,
 started_ms BIGINT NOT NULL,
 ended_ms BIGINT NULL,
 KEY idx_meeting_segment_call(call_id,id),
 FOREIGN KEY(call_id) REFERENCES im_meeting_minutes(call_id) ON DELETE CASCADE,
 CHECK(ended_ms IS NULL OR ended_ms>=started_ms)
);

-- 每个实际接听设备独立授权记录自己的麦克风，其他群成员不能借用该授权。
CREATE TABLE im_meeting_consent (
 call_id BIGINT NOT NULL,
 user_id BIGINT NOT NULL,
 client_id VARCHAR(80) NOT NULL,
 allowed BOOLEAN NOT NULL,
 consented_ms BIGINT NOT NULL,
 ended_ms BIGINT NULL,
 PRIMARY KEY(call_id,user_id,client_id),
 FOREIGN KEY(call_id) REFERENCES im_meeting_minutes(call_id) ON DELETE CASCADE
);

-- 浏览器按短音频片段上传，任务状态与片段唯一键保证补传、重试及重启后仍能接续处理。
-- 转写成功后释放原始音频，只保留标注发言人与时间的文字片段；失败时保留原音频供重试。
CREATE TABLE im_meeting_chunk (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 call_id BIGINT NOT NULL,
 segment_id BIGINT NOT NULL,
 user_id BIGINT NOT NULL,
 speaker VARCHAR(80) NOT NULL,
 client_id VARCHAR(80) NOT NULL,
 chunk_key VARCHAR(80) NOT NULL,
 started_ms BIGINT NOT NULL,
 ended_ms BIGINT NOT NULL,
 trim_start_ms INT NOT NULL,
 trim_end_ms INT NOT NULL,
 audio MEDIUMBLOB NULL,
 state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
 attempts INT NOT NULL DEFAULT 0,
 next_attempt DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 processing_at DATETIME(6) NULL,
 transcript JSON NULL,
 error_message VARCHAR(500) NULL,
 UNIQUE KEY uk_meeting_chunk(call_id,user_id,client_id,chunk_key),
 KEY idx_meeting_chunk_pending(state,next_attempt,call_id),
 KEY idx_meeting_chunk_call(call_id,id),
 FOREIGN KEY(call_id) REFERENCES im_meeting_minutes(call_id) ON DELETE CASCADE,
 FOREIGN KEY(segment_id) REFERENCES im_meeting_segment(id) ON DELETE CASCADE,
 CHECK(state IN ('PENDING','PROCESSING','DONE','FAILED')),
 CHECK(ended_ms>started_ms AND trim_end_ms>trim_start_ms)
);
