-- 旧文本评论的回复目标为空，保留原有讨论排序与计数。
ALTER TABLE community_comment
 ADD COLUMN reply_to_id BIGINT NULL;

-- 同一社区图片只能绑定一篇笔记或一条评论。评论附件独立记录图片顺序。
ALTER TABLE community_image
 ADD COLUMN comment_id BIGINT NULL,
 ADD COLUMN comment_position INT NULL,
 ADD KEY idx_community_image_comment(namespace,comment_id,comment_position),
 ADD CONSTRAINT chk_community_image_binding CHECK(post_id IS NULL OR comment_id IS NULL);
