-- 每位受邀者都有自己的响铃期限；首次实际加入时间用于判断本次是否接听。
ALTER TABLE im_voice_member
 ADD COLUMN invited_by BIGINT NULL,
 ADD COLUMN invited_until DATETIME(6) NULL,
 ADD COLUMN joined_at DATETIME(6) NULL;

-- 结束的通话通过可靠的待写入标志追加到原聊天会话，历史已结束的通话不补造消息顺序。
ALTER TABLE im_voice_call
 ADD COLUMN history_written BOOLEAN NOT NULL DEFAULT FALSE,
 ADD KEY idx_im_voice_history(status,history_written,conversation_id);
UPDATE im_voice_call SET history_written=TRUE WHERE status='ENDED';

-- 系统生成的 CALL 消息与原有文本和图片共用历史记录及未读游标。
ALTER TABLE im_message DROP CHECK im_message_chk_1,
 ADD CONSTRAINT im_message_kind_chk CHECK(kind IN ('TEXT','IMAGE','DOCUMENT','POST','CALL'));
