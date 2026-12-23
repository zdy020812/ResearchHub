-- 原消息编号用于同一会话内的引用回复。转发会创建目标会话中的新消息。
ALTER TABLE im_message
 ADD COLUMN quote_id BIGINT NULL,
 ADD COLUMN forwarded BOOLEAN NOT NULL DEFAULT FALSE;

-- 删除只针对当前用户的聊天记录，保留其他成员的历史、消息序号及媒体文件。
CREATE TABLE im_message_hidden (
 user_id BIGINT NOT NULL,
 message_id BIGINT NOT NULL,
 hidden_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 PRIMARY KEY(user_id,message_id),
 FOREIGN KEY(message_id) REFERENCES im_message(id) ON DELETE CASCADE
);
