# ResearchHub 实际验收记录

## M3b 可靠任务调度验收（2026-12-04）

当前最新累计结果：**Java 55 项、Python 11 项、SSE 解析/重连 6 项全部通过**；前端 typecheck、生产构建、真实 Google Chrome 桌面和 390×844 手机联调通过。M3a 及更早记录保留在下文，当前协议以 M3b 为准。

| 检查 | 本机实际结果 |
| --- | --- |
| `./scripts/backend.sh clean-package` 后完整 package 回归 | 55 tests，0 failures/errors/skipped；包含真实 MySQL/Redis、17 项任务集成测试及原登录/资料/文档回归 |
| `./scripts/worker.sh test` | 11 项通过；检查点、取消、失联、幂等回调、失败前不 ACK、异常消息落库及故障模式隔离 |
| `./scripts/frontend.sh run test:sse` | 6 项通过；逐字节汉字/emoji、CR/LF/CRLF、多行、截断、整数 ID、游标续接/去重/reset 与无写请求副作用 |
| typecheck / build | 通过，保留已有包体积提示 |
| `./scripts/worker.sh acceptance` | 随机临时后端/用户、DB 6 随机子前缀、8 个真实 Python Worker；下述故障和并发断言全部通过 |
| `./scripts/frontend.sh run test:m3b` | Chrome UI 创建真实任务；主动中断 Fetch 流并离线/恢复、Last-Event-ID、增量去重、自动/人工重试、计次、管理员取消/额度、私有隔离与手机布局，无 pageerror |
| Flyway | V1–V8 校验及迁移成功，旧迁移不修改，旧直接 XADD Lua 从干净构建产物移除 |

可靠性实测：

- 100 个不同提交同时竞争每日 20 次：**20 受理 / 80 额度拒绝**，0.718 秒完成这一轮 HTTP 竞争。保留 100 个意图，其中 20 个受理、20 条扣减流水、20 条 TASK 发布；被拒绝意图不混入普通任务列表。相同意图 100 并发的单 ID/单计费另由 Java 集成测试覆盖。
- 5 个临时用户各提交 20 项，8 Worker 完成 100 项 1 秒模拟任务，实测用时 36.734 秒。轮询 SQL 有效租约，观测最大同时运行 **全局 4、每用户 2**；实际执行尝试与计费均为 100。仅为本机功能调度实验，不是模型性能或生产容量指标。
- Worker 在读取消息后、领取运行租约后、提交结果后分别 `os._exit(86)` 真正终止进程。重新启动消费者后均恢复，实际尝试次数依次为 1 / 2 / 1，计费各 1，PEL 最终均为 0；领取后故障沿用持久检查点，旧 token 无法覆盖新运行。
- 只针对临时用户注入 quota_ledger SQL 失败：Redis 已预扣但 SQL 未确认，API 503，持久 CREATED/reservation 保留，移除故障后自动确认，重送返回原 ID/只计费一次。
- 只针对随机测试命名空间注入 Outbox SENT 更新失败：XADD 已成功，重试后同一有效 Outbox 消息仍为 1 条。
- 删除测试命名空间 AI/Stream Key 模拟 Redis 状态丢失，SQL 流水/任务保持；恢复剩余额度与有效任务，而不是恢复满额，最终结果可读取。没有重启或清空共享 Redis 服务。
- FAIL_ONCE 第 2 次成功；RETRY_EXHAUSTION 到第 3 次失败停止；人工重试重复 runVersion 不重复安排。运行取消持久化，永久失败/取消不退还，迟到完成不复活终态。
- SSE 携带游标回放；Java 另生成超过 256 条事件验证 reset 能返回持久中文结果。已建立的 SSE 在退出或禁用后 5 秒内结束；普通用户管理接口 403，管理员/其他用户的私人详情与事件 404。
- 调整每日额度到 0 时已用不清零、新提交 429；配置修改有审计。Chrome 另验证管理员调整后普通用户额度卡同步变为已用不变、剩余 0。

原始记录：[M3B_RESULTS.json](M3B_RESULTS.json)。截图：[实时结果](images/m3b-live-result.png)、[管理员额度](images/m3b-admin-quota.png)、[手机任务中心](images/m3b-task-mobile.png)。复验命令、普通用户与管理员的操作步骤见 [M3b 自测指南](M3B_TESTING.md)。

本轮调试实际修复了 Redis Lua 数值结果被当作表、SQL 控制行共享锁升级死锁、单用户坏 Key 阻塞后续补偿，以及详情查询领先事件回放时可能重复追加输出的问题。早期失败运行没有作为通过结果；定位器和 MySQL CLI 触发器分隔符修正后重新完整验收。

本次只使用既有 researchhub 和 Redis DB 6，测试结束清理明确临时用户/任务/触发器及随机子前缀，保留已有用户、指定管理员和资料；未发邮件、未连接真实模型/GPU。Nginx 配置已改为无缓冲，未运行 Docker/Nginx 容器，也未验收物理 Redis 进程重启、生产部署或真实模型外部副作用。最终 Java/Python 开发服务在本机运行。

---


最新目录跳转体验调整（2026-12-04）：点击后固定目标高亮，跨页距离直接定位，近距离使用最长约 220ms 的可取消过渡；手动阅读时恢复当前章节跟踪。验证重点为跳转过程中的高亮序列，而非只检查最终位置。

最新 Markdown 侧边目录已验收（2026-12-04）：自动章节目录、正文滚动高亮、长目录独立滚动、手机目录面板及无标题/加载失败边界通过真实 Chrome 验证。前端生产构建通过；本次没有新增依赖、后端接口或数据库变更。

最新文档预览链接修复已验收（2026-12-04）：前端生产构建、真实 Chrome M2 全流程通过，新增 Markdown 文内锚点与 PDF 可点击链接的桌面/手机测试。后端与数据库结构未改动。

最新 M3a 单 Redis 教学版已验收：后端累计 **50 项**测试、Python **6 项**测试、前端 typecheck/build、真实 Chrome 任务全流程通过；隔离的 100 并发请求竞争 20 次额度，实际 **20 受理 / 80 拒绝**，没有超发。完整操作步骤见 [M3a 自行测试指南](M3A_TESTING.md)。以下保留各阶段历史验收记录。

最新长描述详情阅读已验收：前端 typecheck/build 和真实 Chrome M2 完整回归通过，本次未改动后端。此前头像自由裁剪验收时后端累计 38 项测试通过；昵称调整为 34 项；M2 初次交付时 32 项后端测试、真实 Chrome 文档全流程、缓存对照实验与 100 次冷缓存竞争通过。详见 [M2 实测与限制](M2.md)。

此前邮箱密码、保持登录与 QQ SMTP 扩展验收：20 项后端测试通过，指定管理员密码登录成功，真实 QQ SMTP 接受本人测试验证码。详见 [登录扩展验收](AUTH_UPDATE.md)。下文保留初次 M0/M1 交付时的测试记录（13 项），不代表当前功能上限。

验收日期：2026-12-03，Asia/Shanghai。本报告只描述本机实际执行结果，不代表公网部署或后续业务验收。

## Markdown 目录跳转体验验收（2026-12-04）

- 目录点击与手动阅读分开处理：点击后立即选中目标，程序过渡中暂停沿途章节高亮；到达后恢复正常滚动跟踪。超过 3/4 阅读视口距离直接定位，近距离过渡最长约 220ms，减少动态效果偏好下全部直接定位。
- 使用浏览器 MutationObserver 记录实际高亮变化：从“补充章节 7”点击“补充章节 16”，序列仅包含第 16 项，正文没有经过中间章节的滚动位置；近距离仍有过渡帧，高亮只显示目标，不回闪到来源章节。
- 连续两次选择后只到达最后目标；滚轮、PageUp 打断后交还正文控制并恢复实际章节高亮，不被旧动画拉回。过渡由组件管理并可取消，避免浏览器原生 smooth 动画继续抢占位置。
- `./scripts/frontend.sh run build` 与 `./scripts/frontend.sh run test:m2` 复验：目录层级/长目录、手机目录和定位、无标题/短文档/错误状态、文内/外链、PDF 连续阅读与链接、资料库权限等继续通过；无 pageerror、未改后端与数据库结构。所有任务使用临时测试账号，结束仅清理自身数据。
- 手动复验：从任意章节点较远的目录项，应直接定位且只高亮目标；点击附近章节，可见短过渡但高亮不逐项跳动；随后滚轮阅读时，应重新随当前位置更新高亮。

## Markdown 侧边目录验收（2026-12-04）

- `./scripts/frontend.sh run build`：TypeScript 与生产构建通过，保留已有 chunk 体积提示。
- `./scripts/frontend.sh run test:m2`：真实 Chrome 使用临时账号与实际上传的 Markdown/PDF，完整资料库回归通过。40 项目录覆盖 h1–h6、中文、行内加粗、重复标题、长标题；代码块里的伪标题和自动脚注辅助标题不进入目录。
- 电脑端验证鼠标/键盘跳转、正文独立滚动驱动章节高亮、目录自身滚动不带动正文；正文滚至末尾时当前目录项自动滚入可见区域。标题与原文共用实际渲染锚点，正文无需手写目录，应用 URL 不变。
- 390 × 844 手机视口验证底部目录展开、选择后关闭并准确定位、顶部按钮持续可用、Esc 只关闭目录继续阅读；目录展开时正文不位移，返回电脑布局后目录恢复。定位为工具栏留出空间，避免标题被遮挡。
- 对本次临时文档内容接口拦截返回无标题文本、从三级标题开始的短文档和 500：验证无空侧栏、层级相对缩进、短文档初始章节正确、点击选择反馈和错误状态不残留目录；不修改实际磁盘文件。
- 原有显式锚点、脚注、MD/PDF 外链新标签页、PDF 命名/直接目标、旋转页和手机链接、连续滚动、文档详情、收藏/筛选/编辑、公共发布/下架与私人权限均回归通过，无 pageerror 或自动外图请求。仅清理临时测试数据，保留原用户资料；未发邮件。

页面证据：[右侧章节目录](images/markdown-toc-desktop.png)、[手机目录面板](images/markdown-toc-mobile.png)、[手机章节阅读](images/markdown-toc-mobile-reading.png)。

## 文档预览链接验收（2026-12-04）

- `./scripts/frontend.sh run build`：TypeScript 编译及 Vite 生产构建通过；既有 chunk 大小提示保留。
- `./scripts/frontend.sh run test:m2`：真实 Chrome 连接既有后端，上传合成 Markdown 与 12 页 PDF，完整资料库流程通过。测试继续使用临时账号，不发邮件，仅清理自身账号、文档、文件和对应 Redis DB 6 数据。
- Markdown：模拟截图中的 `<a id="feilun-data-interview"></a>` 目录，验证显式 id/name、中文与加粗标题、重复标题后缀和脚注前后跳转。滚动仅发生在阅读面板，应用 URL、主页面导航计数和标签页数量不变；测试同时覆盖文档末尾无法完全顶端对齐的自然滚动边界。
- Markdown 外链和 PDF URI 链接：实际点击并观察新标签页加载受控目标页面，`window.opener` 为 null，原阅读页 URL 和预览保留。测试目标由 Playwright 拦截，不需要访问外部站点。
- PDF：实际点击第 1 页内部链接跳至尚未挂载的第 12 页，命名目标跳至第 5 页；页码同步。第 6 页带 90° 旋转和 QuadPoints，点击区域随页面转换；桌面和 390 × 844 手机布局下均可打开外链，手机内部跨页跳转通过。
- 不存在的 Markdown 锚点、相对文件链接提示并保留阅读页面；带事件属性的原始 HTML、脚本和 javascript URL 不执行，PDF 危险 URL 不生成点击区域；无自动外部图片请求、无 pageerror。
- 原有长描述详情、筛选/收藏/编辑、公共导入/发布/下架、私人权限、删除、PDF 连续滚动、页码输入及虚拟渲染回归通过。没有运行无关的后端全套测试或把此前 50 项结果重复计为本次新增测试。

页面证据：[Markdown 文内定位](images/markdown-anchor-jump.png)、[手机文内定位](images/markdown-anchor-mobile.png)、[旋转 PDF 链接](images/pdf-link-annotation.png)。对应测试账号与文件已清理。

## M3a 配额准入与任务中心验收

- `./scripts/backend.sh package`：50 项通过，0 失败、0 错误、0 跳过。原有 38 项回归通过；新增 12 项覆盖不同/相同意图的 100 并发、长期幂等与内容冲突、日切换、Redis 类型错误、额度丢失、正常事务回滚、单调进度与状态机、取消、权限和内部服务鉴权。
- `./scripts/worker.sh test`：6 项 Python 测试通过，覆盖隔离配置、输入不执行、取消、结果保存后 ACK、回调失败不 ACK、非法消息留待排查。Python 3.13.9、redis-py 8.2.0，使用本机独立 venv。
- `./scripts/worker.sh acceptance`：独立临时 Java 后端与真实 Python Worker，使用 researchhub 及 Redis DB 6 的随机测试前缀。100 个并发 HTTP 请求、20 次额度，实际 20 个 202、80 个额度拒绝；MySQL 任务 20、扣减流水 20、Stream 消息 20，剩余 0，重复原 key 返回同一 ID。最终一次并发提交窗口约 0.144 秒；这是功能竞争实验，不代表真实模型吞吐或持续负载性能。环境与原始计数见 [M3A_RESULTS.json](M3A_RESULTS.json)。
- 上述验收实际启动 Python 消费组，覆盖成功、模拟失败、排队/运行取消、重复消息、已提交终态后 ACK，完成后 PEL 为 0；验证停机前尚未领取的任务在新 Worker 启动后执行。没有把未领取消息的读取当作崩溃后 PEL 恢复。
- `./scripts/frontend.sh run test:m3a`：真实 Chrome 连接主 Java 后端与 Python Worker；让后端先受理任务，再人为丢弃浏览器收到的响应。页面显示重试入口，再次提交使用同 key、返回同 ID，仅一条任务/一次扣减。成功结果、失败提示、用相同内容新建、运行取消、刷新恢复和筛选均通过。
- 390 × 844 手机页面无横向溢出，表格可在容器内横向滚动；管理员能查看运行元数据并取消任务，响应及页面不包含其他人的标题、输入和结果；他人任务详情返回 404，无 pageerror。
- 前端最终生产构建通过；既有 chunk 体积提示保留。Java/Python 业务通过真实 MySQL/Redis 联调，无真实模型、无外部邮件。仅清理明确的临时账号、审计、任务、流水、Stream 消息及测试 Key；用户已有文档、头像、账号和指定管理员保留。
- Flyway V7 已应用；既有迁移未改动。当前以宿主机运行验收，未验收 Worker 容器。Outbox、自动重试、运行租约、全局/用户并发限制、PEL 自动恢复、持久补偿与 SSE 明确留待 M3b。

页面证据：[任务中心](images/m3a-task-center.png)、[任务结果](images/m3a-task-result.png)、[手机任务中心](images/m3a-task-mobile.png)、[管理员任务运维](images/m3a-admin-tasks.png)。截图使用已清理的临时账号。

## 长描述详情阅读验收

- `./scripts/frontend.sh run typecheck`、`./scripts/frontend.sh run build`：通过；仍有既有 chunk 体积提示。
- `./scripts/frontend.sh run test:m2`：真实前后端上传长描述 Markdown 和短描述 PDF，长描述才显示入口；验证详情完整呈现长标题、多段描述与长链接，保留换行，脚本样式文本不执行。
- 桌面面板独立滚动时背景列表不滚动；关闭后卡片高度、列表位置、搜索、RAG 标签及“仅看收藏”状态保持。390 × 844 视口从底部展开，内容无横向溢出，底部按钮在视口内；切回桌面恢复右侧面板。
- “预览原文”顺畅进入既有 Markdown 阅读器；私人、公共及管理员公共文档均可打开完整描述，Esc 可关闭。原有 PDF 连续滚动/页码跳转/虚拟渲染/手机适配、标签下拉、收藏、编辑、权限、发布/下架、删除全流程回归通过，无 pageerror 或外部图片请求。
- 使用现有鉴权 API，未增加数据库迁移、依赖或后端业务；仅清理本次随机账号、文档、审计、文件与对应 Redis DB 6 数据，未发邮件。

页面证据：[桌面完整描述](images/document-description-desktop.png)、[手机底部详情](images/document-description-mobile.png)。

## 头像上传与自由裁剪验收

- `./scripts/backend.sh package`：38 项通过，0 失败、0 错误、0 跳过。新增头像真实 JPEG/PNG 上传、更换、恢复默认、512px 内容读取、审计和会话保持测试；验证匿名/CSRF/损坏/伪装/空/超过 5 MB 被拒绝，夹带其他账号 id 不能改动对方资料，禁用所属账号后旧图片拒绝读取。
- 取消固定宽高与总像素限制：实际上传 10000×4000（4000 万像素）PNG、4097×1 超宽图和 1×5000 超高图，均成功输出 512px PNG。大图夹具按扫描行压缩生成，后端选区/子采样解码，验证输出尺寸及像素，不分配整张原图作为测试夹具。
- 真实 MySQL/Redis 下验证失效身份触发事务回滚时新文件清理且旧头像保留；同一账号并发替换两次最终仅保留一个有效文件。JUnit 图片只写独立临时目录并按测试范围清理。
- `./scripts/frontend.sh run typecheck`、`./scripts/frontend.sh run build`：通过；仍有既有 chunk 大小提示。
- `./scripts/frontend.sh run test:avatar`：真实 Chrome 创建临时账号，合成 JPG/PNG，完成选择/预览/取消/保存/替换/恢复默认，验证头像在个人信息、顶部和管理员用户列表显示、刷新后持久化、原 Cookie 不变，非法选择不会替换原头像；旧版本接口返回 404，旧磁盘文件实际删除。
- 浏览器实际选择 6000×5000 三色原图，使用鼠标拖动、滑块键盘、滚轮、加减按钮、重置和方向键调整区域；再切换 390px 手机视口并发送真实触摸事件单指拖动。不同色带的预览像素随选区变化，保存后的 PNG 中心像素与最终预览一致，确认上传的是用户选区。
- 390 × 844 手机布局无横向溢出，无 pageerror。测试使用密码登录，未发邮件，结束仅清理本次账号、审计、头像文件、会话和邮箱限流键；保留既有用户与资料。
- 此前头像接入时重新运行 `./scripts/frontend.sh run test:profile`，昵称保存/清空/回退、跨设备登录保持和手机长昵称布局回归通过；本次仅调整头像裁剪。

页面证据：[上传预览](images/avatar-preview.png)、[自由裁剪](images/avatar-crop.png)、[手机触屏裁剪](images/avatar-crop-mobile.png)、[保存后个人信息](images/profile-avatar.png)、[手机头像](images/profile-avatar-mobile.png)。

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
