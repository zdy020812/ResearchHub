-- 保留 V1 迁移历史；允许只使用手机号注册，密码仅保存 BCrypt 摘要。
ALTER TABLE app_user
 MODIFY email VARCHAR(254) NULL,
 ADD COLUMN phone VARCHAR(20) NULL AFTER email,
 ADD COLUMN password_hash VARCHAR(100) NULL AFTER avatar,
 ADD UNIQUE KEY uk_user_phone (phone),
 ADD CONSTRAINT chk_user_identity CHECK (email IS NOT NULL OR phone IS NOT NULL);
