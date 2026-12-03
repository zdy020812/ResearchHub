-- 旧版本把邮箱前缀自动当作昵称；昵称编辑功能上线后清除这些默认值，使用完整邮箱回退显示。
-- 仅匹配旧的自动生成规则，保留与邮箱前缀不同的已设置昵称。
UPDATE app_user
SET nickname = ''
WHERE BINARY nickname = BINARY SUBSTRING_INDEX(email, '@', 1);
