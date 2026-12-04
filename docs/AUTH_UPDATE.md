# M1 登录扩展：邮箱密码与真实 SMTP

日期：2026-12-03。按用户最新指令，当前仅支持邮箱，不开放手机号注册或登录。

## 当前功能

- 登录页默认“密码登录”，可切换“验证码登录”。两种方式使用同一用户记录、Cookie 与 Redis DB 6 会话。
- 验证码首次登录自动注册普通用户；密码登录不自动创建账号。未设置密码的用户先用验证码登录，在个人信息的“账号安全”设置密码。
- 密码使用 Spring Security BCrypt，随机盐、cost=12，只保存摘要。最低 6 个字符，UTF-8 不超过 72 字节。密码从不出现在用户接口、普通日志或提交的配置中。
- 修改已有密码须提供当前密码。设置/修改密码均增加 auth_version，并撤销全部会话，要求重新登录。当前不提供“忘记密码重置”接口，但用户仍可用邮箱验证码登录。
- 两种登录共享 IP 与邮箱尝试频控，错误密码、无密码、未注册、禁用账号使用相同密码错误消息。
- 保留 CSRF、Origin、USER/ADMIN、禁用与审计规则。无在线角色升级接口。

## 数据迁移

V1 不修改；V2 在原手机号需求提出时已执行，增加了 password_hash 和临时手机号字段；用户改为仅邮箱后追加 V3 移除手机号字段并恢复邮箱 NOT NULL。没有 phone-only 用户，迁移未删除任何用户。当前实际表只保留邮箱与 password_hash；Flyway 历史为 V1/V2/V3，禁止重置库或修改已执行的校验和。

## 管理员

用户指定的管理员已通过显式初始化命令创建，并验证密码登录和管理接口成功。按用户指定设置的密码仅以 BCrypt 摘要保存在数据库，不写入 README、源码或示例。

初始化新管理员时可通过 `ADMIN_INIT_PASSWORD` 环境变量提供密码：

```bash
# 在当前 shell / IDE 安全设置 ADMIN_INIT_PASSWORD 后执行
./scripts/backend.sh admin your-admin@example.org
unset ADMIN_INIT_PASSWORD
```

不提供该变量时仍可创建仅验证码登录的管理员。对于已有 ADMIN，显式提供变量会更新密码并增加会话版本；不允许把既有 USER 自动提升为 ADMIN。

## QQ SMTP

本机被 Git 忽略的 `.env` 已配置 QQ SMTP，文件权限为 0600。真实密码与授权码不写入源码、日志或示例；用户提供的 QQ 登录密码没有用于 SMTP。

配置：`MAIL_HOST=smtp.qq.com`、`MAIL_PORT=465`、`MAIL_AUTH=true`、`MAIL_SSL=true`，`MAIL_USERNAME`/`MAIL_FROM` 为同一发件邮箱，`MAIL_PASSWORD` 为 SMTP 授权码。支持证书身份校验和超时；本地捕获器可用 `USE_LOCAL_MAIL=1` 临时启用。生产 HTTPS 时仍须启用 Secure Cookie。

QQ SMTP 要求开启相关服务并使用授权码，可参考 [QQ 邮箱帮助](https://service.mail.qq.com/detail/0/1087) 和 [腾讯云官方配置说明（PDF）](https://main.qcloudimg.com/raw/document/product/pdf/1207_45116_cn.pdf)。

M4 系统配置扩展后，管理员可在「系统配置 → 邮件发送」保存并切换邮箱，数据库启用项优先于上述环境变量。旧 TLS 发件邮箱首次升级自动加密导入。`USE_LOCAL_MAIL=1` 使用独立测试命名空间，需要重新登录；详细操作见 [系统配置说明](SYSTEM_SETTINGS.md)。

检查 SMTP 连接及认证，不发邮件：

```bash
set -a
source .env
set +a
export JAVA_HOME=$(/usr/libexec/java_home -v 17)
"$JAVA_HOME/bin/java" -jar backend/target/researchhub-backend-0.1.0.jar \
  --spring.main.web-application-type=none --check-mail
```

## 实际验收

- 后端 17 项测试全部通过：保留原 13 项，新增首次设置密码与登录、改密校验及全部会话撤销、不自动注册/不泄露状态/拒绝手机号、密码频控四项集成测试。
- 前端 typecheck/build 通过。真实 Chrome 完成邮箱验证码登录、设置密码、退出后密码登录、权限和管理员操作。
- 双后端实例真实存储/本地 SMTP 回归通过。双实例脚本强制覆盖为本地捕获器，避免向生成的测试邮箱真实发信。
- QQ SMTP TLS 连接与授权码认证成功。
- 经用户明确指定收件地址后，已通过真实 `/api/auth/code` 向本人 QQ 邮箱发送一次验证码，接口 200，SMTP 服务器接受投递。未读取用户收件箱，不将 SMTP 接受描述为收件箱确认。
- 指定管理员实际密码登录成功，`/api/admin/users` 返回 200；验收后退出测试会话，保留该管理员账号及原有用户。
- Docker 缺失、Flyway 兼容提示与前端包体积提示沿用原报告。M2 尚未开始。

## 回归测试不会向真实随机邮箱发信

JUnit 邮件仍使用替身。`tests/e2e.py` 自行将两个临时实例的 SMTP 覆盖为本地捕获器。浏览器脚本默认拒绝真实 SMTP 配置；需要浏览器回归时：

1. 先启动 `python3 infra/smtp_capture.py`。
2. 在后端终端用 Ctrl+C 停止当前实例，再执行 `USE_LOCAL_MAIL=1 ./scripts/backend.sh run`。
3. 前端保持运行，执行 `USE_LOCAL_MAIL=1 ./scripts/frontend.sh run test:e2e`。
4. 验收后用 Ctrl+C 停止本地捕获模式，再执行 `./scripts/backend.sh run` 恢复 QQ SMTP。

这些覆盖不修改 `.env` 中的 QQ SMTP 参数。

## 后续确认：保持登录 7 天

按用户确认的设计，登录页两种方式均默认勾选“保持登录 7 天”。会话 Hash 增加 rememberMe 字段，无新增 MySQL 迁移。勾选后 Redis 与浏览器 Cookie 都在签发后固定 7 天到期；不勾选保持 30 分钟闲置过期。旧 Hash 缺少该字段以及旧 API 省略参数时，继续按普通会话处理。

成功登录且勾选时仅将邮箱写入 `researchhub:remembered-email`；取消勾选会清除该值。密码不写入 localStorage 或应用 Cookie，浏览器密码管理器仍可按 autocomplete 提示保存密码。

本次后端 **20 项测试全部通过**，新增验证码保持登录、密码两种期限及退出撤销、管理员禁用保持会话三项测试；已有改密用例改为验证保持登录会话的全部撤销。通过调整测试自身的 issuedAt 验证一小时闲置后仍有效、接近七天时只剩余相应期限、超过七天拒绝。

前端 typecheck/build 通过。`./scripts/frontend.sh run test:remember` 使用临时管理员、真实 Chrome 持久配置目录与真实数据库/Redis，验证默认勾选、切换登录方式、实际提交参数、7 天 Cookie/Redis、关闭 Chrome 后重新启动恢复登录、主动退出失效、取消勾选后 30 分钟期限，以及只保存邮箱。脚本不发送邮件，结束仅清理自身账号、会话与临时浏览器目录。

截图：[保持登录选项](images/login-remember.png)。应用代码和测试均没有尝试控制浏览器内置“保存密码”提示；该提示由浏览器设置决定。
