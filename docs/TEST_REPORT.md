# ResearchHub 实际验收记录

最新昵称调整已验收：后端累计 34 项测试通过，前端 typecheck/build 通过，真实 Chrome 昵称修改全流程与手机布局验收通过。此前 M2 交付时 32 项后端测试、真实 Chrome 文档全流程（含连续 PDF 阅读、跳转/实时页码和标签下拉筛选）、缓存对照实验与 100 次冷缓存竞争通过。详见 [M2 实测与限制](M2.md)。

此前邮箱密码、保持登录与 QQ SMTP 扩展验收：20 项后端测试通过，指定管理员密码登录成功，真实 QQ SMTP 接受本人测试验证码。详见 [登录扩展验收](AUTH_UPDATE.md)。下文保留初次 M0/M1 交付时的测试记录（13 项），不代表当前功能上限。

验收日期：2026-12-03，Asia/Shanghai。本报告只描述本机实际执行结果，不代表公网部署或后续业务验收。

## 昵称修改增量验收

- `./scripts/backend.sh package`：34 项测试通过，0 失败、0 错误、0 跳过；新增昵称保存/去首尾空白/清空/重复保存、会话保持、审计，以及未登录/缺失/null/超长/控制字符/夹带权限或其他账号字段拒绝测试。
- `./scripts/frontend.sh run typecheck`、`./scripts/frontend.sh run build`：通过；构建仍保留既有 chunk 体积提示。
- `./scripts/frontend.sh run test:profile`：真实 Chrome 使用临时账号密码登录，验证未设置昵称时显示完整邮箱、隐藏用户 ID、保存/取消/清空、顶部与工作台即时更新、刷新持久化、用户列表主名称与邮箱回退，以及第二个独立浏览器上下文仍保持登录并读取最新昵称。
- 390 × 844 手机视口测试 40 字符昵称及清空后的完整邮箱，页面无横向溢出；发现并修正顶部行内文本未应用最大宽度的问题。
- Flyway V6 已应用于 researchhub；仅处理与旧自动生成规则匹配的昵称，未改动用户账号、密码、角色、文档或 Redis 其他项目数据。测试结束只清理本次临时账号、审计与对应 DB 6 会话/邮箱限流键，未发送邮件。
- 既有文档标签测试曾假定公共资料库只存在测试数据；调整为验证本次数据的可见性，保留实际公共文档后完整回归通过。

页面证据：[昵称个人信息](images/profile-nickname.png)、[手机长昵称](images/profile-nickname-mobile.png)。

## 环境

macOS arm64；Zulu JDK 17.0.21；Maven Wrapper 3.10.2；Node 22.23.2。复用现有 MySQL **8.4.13** / `researchhub` 和现有 Redis **8.10.3** / **DB 6**。需求建议 Redis 7.x，本机实际版本更高，未安装、升级、重启或替换用户服务；M1 使用的兼容命令与 Lua 已在实际版本验证。

初次检查 Redis DB 6 无已有 Key，MySQL 无 researchhub schema；本次仅新建 researchhub，并由 Flyway V1 创建项目表。未改动其他业务库。测试随机 Key 在 DB 6 可读、DB 0 不存在，随后仅删除该测试 Key。

## 已通过

| 检查 | 实际结果 |
| --- | --- |
| `./scripts/backend.sh package` | BUILD SUCCESS；包含后端测试和可运行 JAR 打包 |
| JUnit | **13 项通过，0 失败，0 错误，0 跳过**：7 个真实存储集成测试、4 个隔离配置测试、2 个摘要工具测试 |
| MySQL / Flyway | researchhub 连接成功；`flyway_schema_history` V1 / identity / success=1；重复启动只验证、不重复建表 |
| Redis | DB 6 实际 Hash、Set、String、Lua、TTL 读写成功；DB 0 测试 Key 不存在 |
| `./scripts/frontend.sh run typecheck` | 通过 |
| `./scripts/frontend.sh run build` | 通过；Vite 6.4.6 生成生产包 |
| `python3 tests/e2e.py` | 真实 SMTP、本机 MySQL/Redis、两个独立 Java 进程；全部断言通过，结束清理测试实例、账号、会话、邮件 |
| `./scripts/frontend.sh run test:e2e` | 本机 Google Chrome / Playwright 真实前后端页面流程通过，未捕获 pageerror |
| Compose YAML 语法 | 两个文件均由 PyYAML 解析成功；默认配置 services 仅含 mailpit |
| 凭据排除 | `.env`、原始含密码需求文件、捕获邮件、运行日志、构建产物、node_modules 均被 Git 忽略 |

## 具体业务断言

- 随机验证码实际发送到本地 SMTP，并由邮件捕获页读取；不存在通用验证码。
- 首次登录默认 USER；请求提交 role 字段被 400 拒绝。
- 同一验证码并发登录只有一个成功；重复登录 400。
- 验证码 Redis TTL 初始约 300 秒；测试对自身 Key 缩短 TTL 后确认过期返回 400；五次错误后正确码也不能使用。
- 重复发送间隔内返回 429。邮箱/IP 窗口频控为原子计数并设置 TTL。
- 未登录 `/api/me` 返回 401；USER 管理接口返回 403；ADMIN 列表返回 200。
- 显式管理员 CLI 连续运行两次幂等。没有预置邮箱或在线角色升级接口。
- 同一用户的多个会话被禁用后全部失效；重新启用不能恢复旧会话。拒绝禁用管理员；禁用操作生成审计。
- 缺少登录前 CSRF / Origin 返回 403；已登录后伪造 CSRF 返回 403。
- 30 分钟闲置 TTL 与 Cookie 同步续期；绝对期限剩余不足 30 分钟时不会续过 7 天；过绝对期限返回 401；Set 中的过期成员被清理。
- 实例 A 登录、实例 B 读取会话成功；跨实例禁用与退出后旧会话均拒绝。
- 浏览器页面完成登录、刷新恢复、个人信息、普通用户无管理权限、管理员列表、确认禁用/启用、强制重新登录、退出；另查看 390 × 844 的手机登录布局。

页面证据：[登录](images/login.png)、[工作台](images/dashboard.png)、[个人信息](images/profile.png)、[用户管理](images/admin-users.png)、[手机登录](images/login-mobile.png)。截图为本机测试数据，对应账号在验收后已清理。

## 未通过 / 未执行与实际限制

1. **Docker Compose CLI 检查与容器运行未完成。** 本机 `docker compose -f infra/compose.yaml config` 实际返回 `zsh: command not found: docker`（退出 127）。尝试获取独立 Compose 校验程序时下载速度过低，已停止；不能将 YAML 解析视为 Compose 运行通过。默认 Mailpit 与可选完整容器模式均未启动。本机改用已实际验证的标准库 SMTP 捕获器完成全部 M1 流程。安装 Docker 后按 README 的 `config` 命令复验；本次未安装 Docker。
2. Flyway 11.7.2 对 MySQL 8.4 输出 `Flyway upgrade recommended ... latest supported version ... 8.1` 提示。迁移、校验和集成测试实际成功；保留提示，后续部署应复核 Flyway 数据库支持矩阵。
3. 前端构建成功，但有单个 chunk 大于 500 kB 的提示；本次 JS 约 1,062 kB、gzip 338 kB。M1 功能验收不依赖额外性能承诺，后续可按真实加载需求拆分组件。
4. 仅使用本地 HTTP，未验收公网 HTTPS、生产 SMTP、容器构建或其他操作系统；生产部署须配置 `COOKIE_SECURE=true`、正确 Origin、独立凭据与受信代理。

测试期间曾发现浏览器 Cookie 未同步续期和最初端口冲突，均已修正并复验；早期浏览器测试定位器未考虑 Ant Design 中文按钮自动插入空格，修正定位器后完整流程通过。未以失败或跳过的执行代替通过结果。
