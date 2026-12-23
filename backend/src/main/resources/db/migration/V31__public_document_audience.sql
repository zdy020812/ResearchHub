-- 已有公共文档保持全体成员可见。可见范围拥有独立修订号，调整授权不改变原文或索引版本。
ALTER TABLE document
 ADD COLUMN public_scope VARCHAR(10) NOT NULL DEFAULT 'ALL',
 ADD COLUMN audience_revision BIGINT NOT NULL DEFAULT 1,
 ADD CONSTRAINT chk_document_public_scope CHECK(public_scope IN ('ALL','SELECTED'));

-- 指定可见成员以真实账号编号保存。无授权记录的成员不能读取指定范围的公共文档。
CREATE TABLE document_audience_member (
 document_id BIGINT NOT NULL,
 user_id BIGINT NOT NULL,
 PRIMARY KEY(document_id,user_id),
 KEY idx_document_audience_user(user_id,document_id),
 FOREIGN KEY(document_id) REFERENCES document(id) ON DELETE CASCADE,
 FOREIGN KEY(user_id) REFERENCES app_user(id) ON DELETE CASCADE
);
