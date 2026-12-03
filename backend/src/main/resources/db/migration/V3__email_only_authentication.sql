-- 用户调整需求为仅邮箱登录。V2 已在本地执行，因此追加迁移，保留历史校验和。
-- 若存在无邮箱的用户，NOT NULL 校验会拒绝迁移，不会静默删除账号。
ALTER TABLE app_user
 DROP CHECK chk_user_identity,
 DROP COLUMN phone,
 MODIFY email VARCHAR(254) NOT NULL;
