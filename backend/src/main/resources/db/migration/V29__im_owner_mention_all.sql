-- 群主的全体提及按发送时有效成员展开，保留真实提示对象。
-- 同一正文范围允许多个成员命中，读取文字时仍只展示一次「@全体成员」。
ALTER TABLE im_message_mention
 DROP PRIMARY KEY,
 ADD COLUMN all_members BOOLEAN NOT NULL DEFAULT FALSE,
 ADD PRIMARY KEY(message_id,start_offset,user_id);
