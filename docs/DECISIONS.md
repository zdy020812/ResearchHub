# M0 / M1 技术决策

- 以用户原始 V2.1 需求为基线，仅交付 M0/M1。原始文件含本地凭据，保留本地、排除 Git。真实密码只在忽略的 `.env` 中，提交示例使用占位值。
- 本机 Redis 实际为 8.10.3，高于文档建议 7.x；遵循复用现有服务指令，不改版本，兼容性通过真实测试验证。
- MySQL 专用 researchhub，表名用 `app_user` 避免 user 标识符歧义；字段与需求一致。Redis DB 6 + researchhub 命名空间，启动 guard 防止误配。未执行清库、改密码、重装或容器启动数据库。
- 使用 JDK 17 与 Boot 3.5.13，Maven Wrapper 锁定 3.10.2。官方 [Boot 3.5 系统要求](https://docs.spring.io/spring-boot/3.5/system-requirements.html) 确认 Java 17 基线；Maven Central 确认选定版本可获取。依赖兼容性以实际编译、数据库迁移与测试为依据。
- MyBatis-Plus 操作用户，JdbcTemplate 写必要审计，Flyway 维护迁移历史。MySQL 连接明确设置 UTC 会话，显示时区为 Asia/Shanghai。
- 认证使用同源 Cookie；Redis Hash 只保存随机会话凭据的 SHA-256 Key、userId、role、authVersion、issuedAt、csrf。验证码只存邮箱与随机码的组合摘要。Lua 原子限流、消费、创建和续期。会话索引用 Set，续期时清理过期成员。
- Spring MVC 拦截器统一校验登录与 ADMIN 路径；身份放 request attribute，避免 ThreadLocal 线程复用泄漏。服务层再次验证管理员身份；每请求读取 MySQL 用户状态与版本。用户禁用更新与审计同一 MySQL 事务，锁住目标用户行，Redis 撤销失败则事务失败；权威状态校验阻止遗漏或并发创建的旧版本会话。
- 全部写请求验证显式 Origin 白名单与 CSRF，包含登录前接口；拒绝未知字段，防止提交 role 提权。拒绝整个管理员状态修改，覆盖不得禁用最后一个管理员的要求。
- 首个管理员通过显式 CLI 创建，同邮箱管理员幂等；已有 USER 不允许通过 CLI 顺便提升。无线上升级角色接口。管理员账号与密码均不预置。
- 本机 8080/5173 已有其他服务，因此使用 18080/5174，保留其他服务进程。API 代理保留真实 Origin，禁止前端只改 Host 就绕过校验。
- 本机无 Docker、Mailpit。提供等效标准库 SMTP 捕获器及只读邮件 Web 页面，监听回环地址，不向外发邮件；默认 Compose 仅提供 Mailpit。完整容器模式另放独立文件，未运行。
- 后端测试使用真实 MySQL/Redis 的随机子命名空间；JUnit 的邮件替身与实际 SMTP 验收分开记录。双实例测试临时启动两个后端，结束只清理测试自己的数据。

## 用户后续变更：邮箱密码与真实 SMTP

用户先提出邮箱/手机号两种方式，随后明确取消手机号，仅保留邮箱密码和验证码。最新指令覆盖原 PRD 的免密码限制；不进入 M2。增加 BCrypt 密码及个人密码设置，保持原会话与权限体系。V2 已执行，因此通过 V3 撤回手机号字段并保留历史；未删除用户。真实 QQ SMTP 使用授权码和 SSL，凭据只写入忽略的 .env。详见 [登录扩展](AUTH_UPDATE.md)。

## 用户确认：保持登录 7 天

以登录页默认勾选的 rememberMe 选择每个设备的会话期限。固定七天不随访问延长；未勾选继续闲置三十分钟。Hash 缺少标志时按旧规则处理。数据库不保存这个设备选项，避免一个设备切换影响其他设备；本地只记邮箱，密码由浏览器密码管理器保存。退出、改密、禁用逻辑继续适用于长会话。

## M2 文档与缓存

- M2 只上传与预览，不创建虚构索引任务；NOT_INDEXED 明确留待 M4。
- 版本联表和动态分页使用 JdbcTemplate 绑定参数；用户仍由 MyBatis-Plus 管理，不引入重复持久化工程。
- 元数据 revision 是缓存版本，文件版本目前固定 v1。权限投影始终查 MySQL，先鉴权再读元数据缓存。
- 事务内写失效/文件清理任务，提交后尝试删除，调度重试兜底。旧版本回填不能影响新 revision；后台任务只处理项目数据。
- PDFBox 负责结构/页数校验，PDF.js Canvas 负责预览；参考 [PDFBox 3 Loader 官方说明](https://pdfbox.apache.org/3.0/migration.html)、[PDF.js 官方示例](https://mozilla.github.io/pdf.js/examples/)。Markdown 跳过原始 HTML，图片以占位文本展示，避免预览自动向外部发送请求。
- 原文件 UUID 存盘，内容接口重新鉴权；没有静态路径或共享公开直链。
- 缓存指标区分权限查询与完整元数据查询，短样本结果不当作持续压测。复现脚本复制不可变 JAR，避免其他命令重打包正在运行的文件。
