-- 合并转发本身占用一个会话消息序号，历史消息类型继续有效。
ALTER TABLE im_message DROP CHECK im_message_kind_chk,
 ADD CONSTRAINT im_message_kind_chk CHECK(kind IN ('TEXT','IMAGE','DOCUMENT','POST','CALL','MERGED'));

-- 合并记录保存发送时的姓名、时间与原始内容，归属于目标会话中的新消息。
-- 图片复用存储文件，但访问路径以合并记录及条目编号授权。
CREATE TABLE im_merged_item (
 message_id BIGINT NOT NULL,
 item_position INT NOT NULL,
 sender_name VARCHAR(80) NOT NULL,
 sent_at DATETIME(6) NOT NULL,
 kind VARCHAR(16) NOT NULL,
 body TEXT NOT NULL,
 PRIMARY KEY(message_id,item_position),
 FOREIGN KEY(message_id) REFERENCES im_message(id) ON DELETE CASCADE,
 CHECK(item_position BETWEEN 1 AND 50),
 CHECK(kind IN ('TEXT','IMAGE','DOCUMENT','POST'))
);
