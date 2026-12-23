-- 群聊提及与消息一同持久化。成员编号准确区分同名成员，正文范围用于高亮显示。
-- Java 和 JavaScript 都使用 UTF-16 字符偏移，历史姓名在原消息文字中保留。
-- 删除会话或消息时自动清理提及记录。撤回、个人删除和已读判断遵循原消息的状态。
CREATE TABLE im_message_mention (
 message_id BIGINT NOT NULL,
 start_offset INT NOT NULL,
 end_offset INT NOT NULL,
 user_id BIGINT NOT NULL,
 PRIMARY KEY(message_id,start_offset),
 KEY idx_im_mention_user(user_id,message_id),
 FOREIGN KEY(message_id) REFERENCES im_message(id) ON DELETE CASCADE,
 CHECK(start_offset >= 0 AND end_offset > start_offset AND end_offset <= 4000)
);
