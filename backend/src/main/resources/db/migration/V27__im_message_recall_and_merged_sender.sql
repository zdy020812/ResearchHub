-- 合并聊天记录保留原发送者编号，打开详情时可以读取该成员当前的头像。
-- 旧版快照只有姓名、时间和内容，通过同一数据命名空间中的原消息精确恢复编号。
-- 当源消息不存在或匹配到多个发送者时保留空值，由前端使用原姓名首字作为头像。
ALTER TABLE im_merged_item ADD COLUMN sender_id BIGINT NULL;

CREATE TEMPORARY TABLE im_merged_sender_backfill AS
SELECT i.message_id, i.item_position, MIN(original.sender_id) AS sender_id
FROM im_merged_item i
JOIN im_message card ON card.id = i.message_id
JOIN im_conversation target ON target.id = card.conversation_id
JOIN im_message original ON original.created_at = i.sent_at
 AND original.kind = i.kind AND BINARY original.body = BINARY i.body
JOIN im_conversation source ON source.id = original.conversation_id
 AND source.namespace = target.namespace
GROUP BY i.message_id, i.item_position
HAVING COUNT(DISTINCT original.sender_id) = 1;

UPDATE im_merged_item i
JOIN im_merged_sender_backfill recovered
 ON recovered.message_id = i.message_id AND recovered.item_position = i.item_position
SET i.sender_id = recovered.sender_id;

DROP TEMPORARY TABLE im_merged_sender_backfill;

-- 撤回标记保留原消息序号，使所有会话成员可以通过实时同步或历史分页看到撤回提示。
-- 原正文和附件由消息读取、引用、转发及文件授权接口统一禁止再次访问。
ALTER TABLE im_message
 ADD COLUMN recalled_at DATETIME(6) NULL,
 ADD INDEX idx_im_message_recalled(conversation_id, recalled_at, seq);
