-- 群聊与原私聊共享消息、成员、已读游标及通知表。历史私聊的 friend_id 保持原值。
ALTER TABLE im_conversation
 MODIFY friend_id BIGINT NULL,
 ADD COLUMN creator_id BIGINT NULL,
 ADD COLUMN create_key VARCHAR(80) NULL,
 ADD UNIQUE KEY uk_im_group_create(namespace,creator_id,create_key);

-- 群资料独立保存；头像归一化为小尺寸 PNG，避免文件与事务提交不一致。
CREATE TABLE im_group (
 conversation_id BIGINT NOT NULL PRIMARY KEY,
 owner_id BIGINT NOT NULL,
 name VARCHAR(80) NOT NULL,
 remark VARCHAR(500) NOT NULL DEFAULT '',
 avatar MEDIUMBLOB NULL,
 revision BIGINT NOT NULL DEFAULT 1,
 FOREIGN KEY(conversation_id) REFERENCES im_conversation(id) ON DELETE CASCADE
);

-- 新成员从加入时的消息序号开始阅读；退出或被移除后删除成员行，重新入群重新计算边界。
ALTER TABLE im_conversation_member
 ADD COLUMN joined_seq BIGINT NOT NULL DEFAULT 0,
 ADD COLUMN joined_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6);
