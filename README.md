# ResearchHub — AI 科研协作与资源调度平台

当前交付 **M0 + M1 + M2 + M3a + M3b + M4 + M5 + M6 + M7**：邮箱密码/验证码登录、两角色权限、Redis 共享会话、用户资料、私人/公共文档资料库与缓存，以及可靠任务调度、Python 文档解析、Qdrant 向量检索、真实模型问答、页码引用与管理员系统配置（模型 API、验证码发件邮箱）。已增加五卡模拟观测、连续实验预约、科研经验社区、签到及管理统计。前后端均连接真实本机服务；已增加实验版本记录、指标图表与基线对比、可追溯科研报告及本人确认导出。真实 GPU 采集接入已支持自动登记和真实模式，服务器部署步骤见 [GPU 采集指南](docs/GPU_AGENT_SETUP.md)。M7 使用及代码阅读顺序见 [实验与报告](docs/M7.md)。新增 [消息中心](http://127.0.0.1:5174/messages)，支持好友申请、私聊、群聊、WebSocket 实时通知、聊天图片与公开科研资料分享。群主可维护群名称、备注、头像及成员，普通成员可邀请自己的好友。个人与群音视频通话使用 WebRTC，支持来电接听、拒接、静音、摄像头开关、屏幕共享及最小化。

## 技术与目录

- Java 17、Spring Boot 3.5.13、MyBatis-Plus 3.5.9、Flyway 11.7.2（由 Boot 管理）。
- React 18.3.1、TypeScript 5.8.3、Vite 6.4.6、Ant Design 5.x；精确版本与锁文件在 `frontend/`。
- MySQL 使用 `127.0.0.1:3306/researchhub`；Redis 使用 `127.0.0.1:6379` **DB 6**，全部 Key 以 `researchhub:` 开头。
- `frontend/` 前端；`backend/` 后端；`infra/` 邮件捕获与可选容器配置；`scripts/` 启动助手；`tests/` 双实例验收；`docs/` 进度、接口、决策与测试记录。
- `ai-service/` Python 3.11+ 本地模拟 Worker，独立 venv，redis-py 8.2.0；不直接修改 MySQL。

## 实验室服务器 Docker 部署

根目录 `compose.yaml` 是正式 Linux 部署配置，提供 Java、AI、Worker、前端容器及可选 HTTPS/TURN，并复用现有 MySQL `researchhub` 和 Redis DB 6。保留原 `.env` 主密钥和 `.data`，详细源码同步、数据迁移、构建、GPU 采集与逐项验收见 [Docker Compose 部署手册](docs/DOCKER_DEPLOYMENT.md)。

## 本机启动

本机已经生成被 Git 忽略的 `.env` 并填入用户提供的连接参数。**直接使用该文件即可**，无需重新安装或启动数据库。新检出环境才需要复制 `.env.example` 为 `.env`，填写自己的密码。含本地密码的原需求文档也已加入 `.gitignore`。

本机 `.env` 已配置真实 QQ SMTP。升级后首次启动会将该邮箱加密导入「系统配置 → 邮件发送」；之后选择的启用项优先，无需修改 .env 或重启。使用下面的后端和前端命令，在独立终端运行；本地捕获器只在本地回归测试时启用：

```bash
# 可选：本地 SMTP 捕获器，Python 3.9+，无第三方依赖
python3 infra/smtp_capture.py

# 终端一：后端（脚本自动加载根 .env，并在 macOS 选用已有 JDK 17）
./scripts/backend.sh run

# 终端二：前端（脚本加载 NVM，并选择 .nvmrc 中的 Node 22.23.2）
./scripts/frontend.sh ci
./scripts/frontend.sh run dev
```

访问 [前端](http://127.0.0.1:5174)、[本地邮件（仅捕获模式）](http://127.0.0.1:8025)、[健康检查](http://127.0.0.1:18080/actuator/health)。前端只使用同源 `/api`，由 Vite 转发到后端 18080。本机 8080 和 5173 已被其他服务使用，因此选择 18080 和 5174；启动时严格检查前端端口，避免悄悄换端口导致 Origin 校验失败。用 Ctrl+C 停止各自终端中的服务。

脚本不会修改系统默认 Java，也不会安装数据库。若不用脚本，手动运行方式是：

```bash
set -a
source .env
set +a
export JAVA_HOME=$(/usr/libexec/java_home -v 17) # macOS；其他系统设置到已有 JDK 17
export PATH="$JAVA_HOME/bin:$PATH"
cd backend
./mvnw spring-boot:run
```

Spring Boot 本身不自动读取任意 `.env`；脚本中的 `source` 才是加载步骤。Linux/Windows 也可在 IDE Run Configuration 注入 `.env.example` 所列变量，并使用 JDK 17 启动主类。

### 首次数据库迁移

本机 `researchhub` 库已创建，Flyway V1～V30 已成功执行（含资料库、可靠任务调度、模型、邮箱、GPU预约、社区统计与定位打卡、实验报告及即时通讯）。其他环境若尚未建库，可手动执行（交互输入本地 MySQL 密码）：

```bash
mysql -h 127.0.0.1 -P 3306 -u root -p -e 'CREATE DATABASE IF NOT EXISTS researchhub DEFAULT CHARACTER SET utf8mb4;'
redis-cli -h 127.0.0.1 -p 6379 --askpass -n 6 PING
```

启动时会校验 MySQL schema 为 `researchhub`、Redis DB 为 6、Key 前缀以 `researchhub:` 开头，误配直接失败。迁移脚本创建 `app_user`、`audit_log`；历史迁移禁止修改，后续通过新版本 SQL 演进。所有数据库时间写入 UTC。

### 初始化首个管理员

选择尚未注册为普通用户的邮箱，显式执行：

```bash
./scripts/backend.sh admin your-admin@example.org
```

命令打包后启动一次无 Web 模式，创建管理员并退出；对相同管理员邮箱重复运行无副作用。已有普通用户邮箱会被拒绝提升权限。管理员可以用邮箱验证码登录，也可以通过 `ADMIN_INIT_PASSWORD` 环境变量显式设置密码。用户指定的管理员已创建并保留，可直接使用；其他验收测试账号已清理。密码只保存 BCrypt 摘要。详见 [登录扩展说明](docs/AUTH_UPDATE.md)。

### 使用 Mailpit（可选）

如果已安装 Docker，可用 Mailpit 代替 Python 捕获器（二者占用相同端口，选择一个）：

```bash
docker compose -f infra/compose.yaml config
docker compose -f infra/compose.yaml up -d
# http://127.0.0.1:8025 查看邮件；SMTP 127.0.0.1:1025
```

这里的 `infra/compose.yaml` **仅有 Mailpit**。`infra/compose.full.yaml` 是早期独立演示配置，可能启动自己的数据库容器，不用于保留既有数据的正式部署。正式部署使用项目根目录 `compose.yaml`。旧演示配置不暴露容器 MySQL/Redis 端口。需要另外设置 `CONTAINER_MYSQL_ROOT_PASSWORD`、`CONTAINER_MYSQL_PASSWORD`、`CONTAINER_REDIS_PASSWORD`，使用独立容器凭据。完整容器模式没有在本机运行验收，详见测试报告。

## 消息操作

群聊输入框输入 @ 可以搜索并选择群成员，支持一次提及多位成员。只有当前群主能选择「全体成员」，服务端按发送时的有效群成员生成提醒。被提及者会收到实时弹窗，消息中心和群会话显示专属未读提醒；免打扰群的 @ 提及仍会提醒，阅读、撤回或删除后自动消除。

在私聊或群聊中右键点击消息，或点击气泡旁的更多按钮，可以复制消息、引用回复、转发及删除。进入多选后，每次最多勾选 50 条消息，支持批量复制、逐条转发或合并转发到好友或群聊，以及仅移除本人聊天记录。合并转发将多条消息整理为一张聊天记录卡片，点开后查看原发送者、当前头像、发送时间、文字、图片和仍公开的资料。发送者可在消息发送后的两分钟内撤回普通消息，双方或群成员实时看到撤回提示，原消息的搜索、引用、转发及附件访问随之失效。本人撤回的文字消息可点击提示旁的「重新编辑」，恢复原文字到输入框，修改后作为新消息发送。已有未发送草稿时会先确认是否替换。此前独立转发的消息副本仍按目标会话授权。已有聊天记录可以再次转发，也可以展开后与其他消息重新合并（合并后的总条数最多 50 条）。图片可复制到支持图片剪贴板的浏览器，通话记录可复制、引用或删除。引用和转发保留会话及公开资源的权限校验。

## 音视频通话与屏幕共享

在消息中心打开好友会话或群聊，点击「语音通话」或「视频通话」（群聊有对应的群通话按钮）。发起群通话前可选择本次受邀成员，再允许浏览器访问麦克风。来电会在登录后的任意页面显示，接听后可静音、挂断、拖动标题栏移动窗口或最小化窗口，继续使用平台其他功能。群聊中的成员头像可用于查看成员资料、添加好友或进入私聊。群成员的挂断只退出自己的媒体连接。进行中的群通话可以继续邀请群成员，每位受邀人有独立的响铃期限。新通话结束后会自动在原聊天记录中显示音视频类型、通话时长、屏幕共享标记及接听结果，未接来电计入未读消息。

语音、视频和群通话均支持 AI 会议纪要。发起者在通话窗口点击「开始 AI 纪要」，可随时暂停、继续；实际接听成员会看到录制状态并选择是否授权本人的语音。每次继续记录新的时间区间。音频通过本机 faster-whisper 多语言模型识别并按发言人、时间保存，成功识别后清除原音频。结束通话后自动使用系统配置中启用的 CHAT 大模型生成会议总结、决策、待办事项和未决问题。实际参会成员可从通话记录查看时间线、复制或下载 Markdown，发起者可重试失败的总结。会议实时转写采用约 6 秒录音切片及并行识别，实时和历史纪要、导出文字统一为简体中文。主持人单独离开群通话会自动暂停纪要，最后一位成员退出后自动总结。此功能不计入 AI 问答或后台任务的每日额度。

本机语音识别依赖 `ai-service/requirements.txt`，支持由 `MEETING_ASR_MODEL` 指定 faster-whisper 模型路径（默认使用本地缓存的 base 多语言模型，首次缺少权重会下载），`MEETING_ASR_LANGUAGE` 默认中文，配置为 `auto` 可自动识别语言。会议文字会提交给已启用的对话模型，音频只在本机 AI 服务内部处理。


视频来电可选择「视频接听」或「仅语音接听」。所有通话中均可控制摄像头、点击「共享屏幕」并在浏览器选择整个屏幕、应用窗口或标签页。共享期间摄像头与麦克风可独立使用，其他成员可以全屏查看共享画面。点击「停止共享」、浏览器的停止共享按钮或挂断都会关闭相应的采集轨道。

本机 localhost 支持浏览器访问媒体设备；其他设备通过域名/IP 使用时应配置受信任的 HTTPS。音频、摄像头及共享屏幕通过 WebRTC 加密传输，服务端负责鉴权、通话状态与信令。群聊使用成员之间的 Mesh 连接，适合实验室小组会议。

跨网络时根据实际网络配置 `IM_STUN_URL`、`IM_TURN_URL`、`IM_TURN_USERNAME`、`IM_TURN_CREDENTIAL`，本项目未内置 TURN 中继服务。群聊适合实验室小组通话，实际媒体连通性取决于各成员的网络及浏览器媒体权限。

## 配置

| 变量 | 默认 / 用途 |
| --- | --- |
| `MYSQL_HOST / MYSQL_PORT` | `127.0.0.1 / 3306` |
| `MYSQL_DATABASE` | 固定 `researchhub`，其他值拒绝启动 |
| `MYSQL_USERNAME / MYSQL_PASSWORD` | 用户名默认 root；密码从本地环境注入 |
| `REDIS_HOST / REDIS_PORT / REDIS_PASSWORD` | 现有 Redis 的地址与密码 |
| `REDIS_DATABASE` | 固定 6，其他值拒绝启动 |
| `REDIS_PREFIX` | `researchhub:`，测试使用其下独立随机前缀 |
| `MAIL_HOST / MAIL_PORT` | `127.0.0.1 / 1025`，默认本地捕获器；本机 .env 已覆盖为 QQ SMTP |
| `MAIL_USERNAME / MAIL_PASSWORD / MAIL_FROM` | 启动默认邮箱、SMTP 授权码与发件人；数据库启用项优先 |
| `MAIL_AUTH / MAIL_SSL / MAIL_STARTTLS` | QQ 465 使用 true / true / false |
| `MAIL_BOOTSTRAP_ENABLED` | 默认 true；首次加密导入已有 TLS 启动邮箱，不覆盖管理页面选择 |
| `SERVER_PORT` | 18080 |
| `COOKIE_SECURE` | 本机 HTTP 为 false，HTTPS 部署必须 true |
| `ALLOWED_ORIGINS` | 默认包括本机前端 5174；更改前端地址时同步设置 |
| `SPRING_PROFILES_ACTIVE` | local |

验证码有效 5 分钟，每邮箱发送间隔 60 秒、每小时最多 10 次，每 IP 每小时最多 20 次；单个验证码最多尝试 5 次，登录另限制每邮箱每 15 分钟 10 次、每 IP 每小时 30 次。错误响应不透露邮箱是否注册或被禁用。选择本地捕获模式时邮件只进入捕获器；真实 SMTP 模式发送到输入邮箱。验证码不返回给前端或输出到业务日志。

会话为 HttpOnly / SameSite=Lax Cookie + Redis Hash。登录页默认勾选“保持登录 7 天”：勾选后可在固定 7 天内关闭/重开浏览器直接使用，到期重新登录；取消勾选则闲置 30 分钟过期，仍受 7 天绝对期限约束。Cookie 与 Redis 使用一致的期限。所有写接口要求白名单 Origin 和 CSRF；管理员权限及用户状态在服务端验证。禁用会增加 `auth_version` 并撤销全部登录，会话身份以 MySQL 为准。开发模式 IP 限流采用直连地址；正式 Docker 配置通过本机可信 Nginx 代理链取得客户端 IP。

## 测试与手动验收

```bash
./scripts/backend.sh test           # 真实 MySQL/Redis，随机测试 Key 与用户，自动清理
./scripts/backend.sh package
./scripts/frontend.sh run typecheck
./scripts/frontend.sh run build
./scripts/frontend.sh run test:remember # 真实 Chrome 关闭/重开回归；仅密码登录，不发邮件
./scripts/frontend.sh run test:profile  # 需先打包后端并启动前后端；临时账号验收昵称修改，不发邮件
./scripts/frontend.sh run test:avatar   # 临时账号 + 合成 JPG/PNG，验收头像上传，不发邮件
python3 tests/e2e.py                # 打包后运行，需 Python SMTP 捕获器；临时启两个实例并清理
USE_LOCAL_MAIL=1 ./scripts/frontend.sh run test:e2e # 需后端同样用 USE_LOCAL_MAIL=1 启动；详见登录扩展说明
```

`tests/e2e.py` 需要 18081、18082 空闲，会调用显式管理员命令，验证真实邮件、双实例共享、权限、禁用撤销、退出及 DB 6/DB 0 隔离。只清理自己创建的邮箱、审计、邮件文件及随机 Redis 前缀。JUnit 中邮件发送用替身获取验证码，SMTP 真实传输另由双实例与浏览器验收覆盖。

手动验收：

1. 登录页输入任意有效测试邮箱，点击获取验证码，在本地邮件页查看后登录；首次验证码登录账号为普通用户；可在个人信息设置密码，再切回密码登录。
2. 刷新页面仍处于登录态，进入个人信息；直接打开 `/admin/users` 显示无管理权限。
3. 用命令初始化的管理员邮箱登录，进入用户管理，禁用某个普通用户；该用户再次请求接口或刷新即返回登录页。
4. 重新启用该用户，旧会话仍失效，需要重新获取验证码；管理员自身没有禁用入口。
5. 退出登录，再请求 `/api/me` 返回 401；同一个验证码不能重复登录。

密码登录与真实 QQ SMTP 配置见 [登录扩展说明](docs/AUTH_UPDATE.md)。测试脚本拒绝把生成的随机收件人发送到真实 SMTP；本地回归需按该说明切换捕获模式。

浏览器测试使用 Playwright 驱动本机 Google Chrome，临时通过显式命令创建管理员，在 UI 中完成登录与管理操作，结束按生成的邮箱清理。`MYSQL_CLI`、`REDIS_CLI` 可覆盖浏览器测试的本机客户端路径，`BROWSER_CHANNEL` 可选择已安装的浏览器。

详细实际结果见 [测试报告](docs/TEST_REPORT.md)，接口见 [API](docs/API.md)，当前范围与下一步见 [开发进度](docs/PROGRESS.md)。页面截图在 `docs/images/`。

“保持登录”只在本地保存邮箱，密码交由浏览器密码管理器保存；退出、修改密码和禁用账号仍会使相关会话失效。已有旧会话维持原期限，重新登录并保持勾选后启用 7 天模式。

在 [个人信息](http://127.0.0.1:5174/profile) 点击昵称旁的“修改”，可设置最长 40 字符的昵称，也可清空。平台统一优先显示昵称；未设置时显示完整注册邮箱。保存立即生效并持久化，不影响登录状态；其他设备刷新后可见。个人信息不再显示用户 ID。启动时 Flyway V6 自动清除旧版本生成的邮箱前缀昵称，保留其他昵称。

点击头像或“更换头像”，选择 JPG / PNG 后，可拖动图片自由选择裁剪区域，用滚轮、滑块或加减按钮缩放，方向键微调；支持重置和手机单指拖动，右侧/下方实时显示圆形头像预览。确认后点击“保存头像”，也可取消或“恢复默认”。原图不限制宽高，文件最大 5 MB；只上传最终选区的 512 × 512 PNG，原图不上传、不保存。个人信息、顶部和用户列表同步显示，刷新后保留，不影响登录状态。

头像默认存放在 `.data/avatars/`（忽略 Git）；`AVATAR_STORAGE_ROOT` 可指定绝对路径。应与 researchhub 数据库一同备份，重新部署时保留该目录。复用已有 `app_user.avatar` 字段，无新增迁移或依赖。读取图片也要求登录；更换或移除后旧地址立即失效，旧文件在事务提交后清理。若磁盘故障导致清理失败，日志会出现 `Avatar cleanup failed`，当前头像不受影响；运维可比对数据库中的 `/api/avatars/` 引用清理遗留文件。


## M2 文档资料库

打开 [资料库](http://127.0.0.1:5174/library) 上传自己的 PDF / Markdown；管理员另有 [公共文档管理](http://127.0.0.1:5174/admin/library)。文件保存在根目录 `.data/documents/`（忽略 Git），可通过 `DOCUMENT_STORAGE_ROOT` 指向绝对路径。默认 PDF 最大 20 MB、UTF-8 Markdown 最大 2 MB。

文档详情缓存使用 Redis DB 6、revision、空值缓存、带 owner 的互斥锁和提交后删除/持久重试。权限始终校验 MySQL；管理员也不能读取他人的私人文档。`DOCUMENT_CACHE_ENABLED=false` 可关闭文档元数据缓存，保持鉴权。

新依赖安装后重启前端；PDF.js 资源由 predev/prebuild 自动复制。当前只预览原文件，页面明确标记尚未建立 AI 索引。

```bash
./scripts/backend.sh package
./scripts/frontend.sh ci
./scripts/frontend.sh run typecheck
./scripts/frontend.sh run build
./scripts/frontend.sh run test:m2
python3 tests/m2_cache_experiment.py
```

详细接口、手动验收、存储/备份、缓存一致性、真实测试与性能边界见 [M2 交付说明](docs/M2.md) 与 [缓存实验原始结果](docs/M2_CACHE_RESULTS.json)。

PDF 现支持滚轮连续阅读、回车/按钮跳转及实时当前页，工具栏保持可见；标签筛选为可搜索下拉框，选项来自当前文档库全部文章的去重标签。刷新资料库并重新打开预览即可使用。

卡片描述默认显示两行，只有实际被截断时才显示“查看完整描述”。点击后，电脑端打开右侧详情面板，手机端从底部展开，完整展示标题、作者、标签和保留换行的描述；长内容可在面板内滚动，底部可直接“预览原文”。关闭后保留搜索、标签、收藏筛选和列表位置，卡片不会被撑开。私人文档、公共知识库和公共文档管理均支持。

## M3b 可靠任务中心与模拟 Worker

打开 [任务中心](http://127.0.0.1:5174/tasks)，管理员另有 [任务运维](http://127.0.0.1:5174/admin/tasks)。本阶段仍只模拟执行；默认每日 20 次、全局同时 4 项、每用户 2 项。受理计次，失败/取消不退还，同任务的最多 3 次尝试不重复计次。详情支持实时进度、断线续接、重试及刷新恢复结果。

```bash
./scripts/worker.sh setup       # 仅首次：独立 venv 与服务凭据；已有配置直接复用
./scripts/backend.sh run        # 等后端健康检查 UP
./scripts/frontend.sh run dev   # 独立终端
./scripts/worker.sh run         # 独立终端；每进程串行，可多开使用运行槽位
```

升级先停止旧 M3a Worker，再启动新版 Java 与 Worker。默认租约 12 秒，Worker 异常退出后按持久计划重试，旧回调不能覆盖新运行；Redis AI 状态丢失时按 MySQL 流水与任务恢复。管理员可调整用户额度与并发，不读取他人的私人内容。

```bash
./scripts/backend.sh clean-package
./scripts/worker.sh test
./scripts/worker.sh acceptance           # 独立测试进程/随机账号前缀，不扣本人额度
./scripts/frontend.sh run test:sse
./scripts/frontend.sh run typecheck
./scripts/frontend.sh run build
# 等 build 完成后，再测试开发页面；要求前后端和主 Worker 正常运行
./scripts/frontend.sh run test:m3b
```

自己如何验证正常执行、故障恢复、重连和管理权限，见 [M3b 自行测试指南](docs/M3B_TESTING.md)；架构及恢复边界见 [M3b 交付说明](docs/M3B.md)，实际数据见 [M3B_RESULTS.json](docs/M3B_RESULTS.json)。M3a 文档保留为历史教学版本，当前唯一任务生产者为 Outbox。宿主机运行已经验收，容器部署尚未验收；该节为 M3b 历史调度说明；当前 M4 在其上继续实现真实文档问答。


## GPU 只读采集预接入

真实 NVIDIA GPU 采集与部署见 [单服务器采集脚本与接入步骤](docs/GPU_AGENT_SETUP.md)。同机部署时采集器通过本机 HTTP 上报，跨服务器使用 HTTPS。真实模式未收到数据前显示等待上报。

## M4 真实模型与科研问答

管理员进入 [系统配置 → 模型 API](http://127.0.0.1:5174/admin/settings?tab=models)，可以添加多家厂商、多组 API Key，分别选择启用的对话和 Embedding 配置。用户提供的 DeepSeek 已加密保存并启用，模型为 `deepseek-flash`；列表仅显示密钥末四位，编辑留空可保留，切换后新任务使用新配置。

[系统配置 → 邮件发送](http://127.0.0.1:5174/admin/settings?tab=mail) 支持多组 QQ、网易 163/126/Yeah 和其他 SMTP 邮箱。填写邮箱与授权码保存，再点击「启用此邮箱」；SMTP 连接与认证成功后，新验证码立即使用该邮箱。失败保留原启用项，测试连接不发邮件，授权码加密且不回显。使用与运维见 [系统配置说明](docs/SYSTEM_SETTINGS.md)。原 `/admin/models` 自动跳转到模型标签页。

普通用户进入 [AI 科研问答](http://127.0.0.1:5174/chat)，选择自己的或公共资料，建立索引后提问。支持多轮、SSE、PDF 页码/Markdown 章节引用、停止生成、历史恢复和多文档后台分析。真实外部调用前需确认发送所选片段；初版验收使用合成资料；后续质量复验使用用户已选择并要求改进的两篇论文及同一已配置模型，详情见 [RAG 质量报告](docs/RAG_QUALITY.md)。未启用模型时明确显示模拟，不伪装真实生成。

Docling 本地版面/表格解析 + LlamaIndex 句段切分 + Qdrant dense/BM25 混合检索，命中后提供完整页/章节；默认本地多语言 Embedding + Qdrant 持久 local mode，不依赖 Docker 或新增数据库服务；已有 MySQL / Redis DB 6 继续复用。`./scripts/ai.sh setup` 仅准备 Python venv、依赖及本机加密主密钥；当前机器已准备完成。模型权重、向量、原文件和主密钥均不提交 Git。

在独立终端运行（已运行时直接刷新页面，不要重复启动）：

```bash
./scripts/backend.sh run        # 18080；先等待健康检查 UP
./scripts/ai.sh run             # 18100；一个进程持有 .data/qdrant
./scripts/worker.sh run         # M4 Worker 协议 4；可多开 Worker
./scripts/frontend.sh run dev   # 5174
```

任务中心的“创建模拟任务”用于演示调度；日常请按“资料库上传 → 建立索引 → AI 科研问答”使用，具体入口、状态和配额见 [工作流说明](docs/M4_TESTING.md#日常工作流与任务中心)。

普通问答默认每天 100 轮，多文档分析、科研报告及模拟任务共享默认每天 20 次后台额度。文档索引不限每日次数，运行继续受 4 / 2 并发上限约束。模型请求频率与 Token 预算另行保护，已产生的厂商费用不因取消自动退还。

```bash
./scripts/backend.sh package
./scripts/ai.sh test
./scripts/frontend.sh run test:sse
./scripts/frontend.sh run typecheck
./scripts/frontend.sh run build
# build 完成后，四项开发服务在线，再执行：
./scripts/frontend.sh run test:m4
./scripts/ai.sh acceptance  # 隔离测试；3 次真实合成资料调用，其余为本地检索与 mock 故障测试
```

[完整启动与自测步骤](docs/M4_TESTING.md)、[技术实现与边界](docs/M4.md)、[原始验收数据](docs/M4_RESULTS.json)。API Key 加密主密钥 `MODEL_MASTER_KEY` 必须和数据库分开备份；可选远端 Qdrant / Docker 方案尚未运行验收。M4 交付记录保留；当前继续完成 M5，见下节。

Markdown 原文完整性、层级上下文与全文读取的修复说明和自测见 [Markdown 正文报告](docs/MARKDOWN_RAG_FIX.md)。


## M5 五卡模拟观测与预约

打开 [算力中心](http://127.0.0.1:5174/resources)，查看一台服务器五张模拟5090的显存、利用率、温度、功耗、风扇和历史曲线。「预约实验」选择开始时间和预计时长，一次提交连续时间，「我的预约」查看后台确认、续约、核验实际占用、取消或提前结束并释放剩余时间。管理员在「GPU管理」切换场景、维护设备、发布时段和处理预约。

开发环境通过 `./scripts/gpu-mock.sh` 启动模拟采集。真实服务器部署设置 `GPU_REAL_ONLY=true` 和 `GPU_AUTO_REGISTER=true`，运行 `./scripts/gpu-agent.sh setup`、重启后端，再运行 `./scripts/gpu-agent.sh --once` 验证。随后用 tmux 常驻采集器，完整步骤及故障排查见 [GPU 采集指南](docs/GPU_AGENT_SETUP.md)。

使用、启动、可靠性设计、并发与故障验收见 [M5说明](docs/M5.md)，原始数据见 [M5_RESULTS.json](docs/M5_RESULTS.json)。

长实验预约已改为按起止时间/预计时长一次提交，支持跨天、续约和提前释放，见 [交互设计与验收](docs/GPU_EXPERIMENT_BOOKING.md)。

## M6 科研经验社区与统计

打开 [经验社区](http://127.0.0.1:5174/community)，编写Markdown笔记，插入图片、代码和表格。默认保存为私密草稿，明确确认后公开给已登录成员。成员可以点赞、收藏、评论、关注作者，在关注动态中滚动阅读，并查看共同关注及自己的签到日历。评论支持纯文字、纯图片及图文混合（最多九张 PNG/JPG 图片），点击缩略图查看大图，也可选择具体评论进行回复。撤回、下架和账号停用后按当前权限过滤内容及图片。

管理员在 [社区管理](http://127.0.0.1:5174/admin/community) 带原因下架或恢复公开笔记，在 [平台统计](http://127.0.0.1:5174/admin/statistics) 查看7/30天趋势和解释口径。UV只计已登录成员主动访问社区，使用HLL近似去重并明确标注；不读取私人文档或聊天内容。社区笔记不会自动加入RAG公共知识库。

MySQL持久化事实，Redis的ZSet、Set、Bitmap、HLL作为可重建投影。此前的三个普通测试账号及其演示笔记已于 2026-12-22 清理。使用、权限和恢复说明见 [M6](docs/M6.md)，接口见 [API](docs/API.md)，实际验收见 [M6_RESULTS.json](docs/M6_RESULTS.json)。

社区图片现在先本地编辑，支持双向旋转、自由裁剪、缩放/重置与JPEG EXIF方向校正，确认后上传并插入正文光标位置。使用、测试账号初始化与验收见 [图片编辑与测试内容](docs/COMMUNITY_IMAGES.md)。

正文图片还可改写为 `<img src="原图片地址" width="50%" />` 或 `width="300"`，设置百分比/像素显示宽度，高度自动且不超出容器；支持预览、发布详情和管理员预览。

「每日签到」已升级为 [我的打卡](http://127.0.0.1:5174/attendance)：当天可以反复签到/签退，记录本次位置及精确服务器时间，累计每段时长；管理员在 [打卡管理](http://127.0.0.1:5174/admin/attendance) 查看每位成员明细。定位失败可注明原因，不伪造位置。社区图片上传上限为10MB。使用与API边界见 [定位打卡说明](docs/ATTENDANCE.md)。

## 初学者源码阅读

后端Java类与方法、前端组件和关键数据流已补充中文注释。建议先阅读 [源码导读](docs/CODE_READING_GUIDE.md)，沿一次改昵称请求理解 Controller、Service、数据库与前端，再学习事务、后台任务和资料问答。

## 统一代码格式

Java、React/TypeScript、CSS、Maven XML与浏览器测试使用同一份 [Prettier配置](.prettierrc.mjs)，统一两空格缩进、100列目标行宽、换行和空格。工具作为前端开发依赖固定版本，执行一次 `./scripts/frontend.sh ci` 即可安装。此前补充的中文注释也会保留。

```bash
# 在项目根目录执行：整理前后端及相关测试源码
./scripts/frontend.sh run format
# 只检查，不修改文件；适合提交前或CI使用
./scripts/frontend.sh run format:check
```

格式化范围由 `frontend/package.json` 的脚本明确列出。已执行的Flyway迁移、原始资料、运行数据、第三方依赖和生成文件不参与格式化，避免修改迁移校验和或批量重写用户数据。编辑器可读取 [.editorconfig](.editorconfig) 使用一致的基础缩进与换行规则。
