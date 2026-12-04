# ResearchHub API（M0 / M1 / M2 / M3a / M3b / M4 / M5）

## M5 GPU 观测与预约

连续实验预约、续约、按范围查询可用时间与提前释放的新增协议见 [GPU_EXPERIMENT_BOOKING.md](GPU_EXPERIMENT_BOOKING.md)。

| 方法 | 路径 | 权限与用途 |
| --- | --- | --- |
| GET | `/api/resources/gpus`、`/api/resources/servers` | 登录；登记设备、服务端来源和最近采样状态 |
| GET | `/api/resources/gpus/{id}/history` | 登录；最近120次采样，保留24小时 |
| GET | `/api/resources/gpus/{id}/slots?date=YYYY-MM-DD` | 登录；按北京时间日期查询30分钟时段，不返回预约者身份 |
| POST | `/api/reservations` | 登录；`{deviceId,from,to,purpose}` + Idempotency-Key，连续实验一次受理；兼容旧 `{slotId}`，202表示确认中 |
| GET | `/api/reservations`、`/api/reservations/{id}` | 仅本人；状态、原因、使用结果，列表最新200条 |
| POST | `/api/reservations/{id}/cancel` | 本人；未来预约可取消，重复取消幂等 |
| POST | `/api/reservations/{id}/usage` | 本人；`{status:IN_USE/USED/CONFLICT/NOT_USED}`，开始后记录使用情况 |
| POST | `/api/admin/gpu-servers` | ADMIN；`{id,name}`，登记真实服务器，来源不能由客户端伪造 |
| POST | `/api/admin/gpus` | ADMIN；`{serverId,uuid,index,model,memoryTotalMiB}`，登记真实显卡 |
| POST | `/api/admin/gpus/{id}/enabled` | ADMIN；`{enabled}`，有效预约需先处理才能停用 |
| POST | `/api/admin/gpus/{id}/slots` | ADMIN；`{from,to}` ISO时间，未来30天内的整点/半点，单次最多7天 |
| POST | `/api/admin/gpu-slots/{id}/enabled` | ADMIN；`{enabled}`，已有预约先处理，不能重开过去时段 |
| GET | `/api/admin/reservations` | ADMIN；运维查看最近200条登记 |
| POST | `/api/admin/reservations/{id}/cancel` | ADMIN；`{reason}` 必填，已开始时段取消后关闭，不重开 |
| POST | `/api/admin/gpu-scenario` | ADMIN；`{scenario:NORMAL/TRAINING/CONFLICT/RELEASE/PARTIAL_LOSS/OFFLINE/STOPPED}` |

所有 `/api` 写接口继续要求 Origin/CSRF，普通用户不能访问管理接口；管理员不能借本人详情接口读取他人预约，需使用显式管理接口。

`POST /internal/gpu/telemetry` 为真实采集，`POST /internal/gpu/mock-telemetry` 为模拟采集，使用不同凭据；`GET /internal/gpu/mock-config` 只允许模拟凭据。JSON批次最多16张卡、16KiB，字段为 `{serverId,collectedAt,gpus,generation?}`；GPU字段为uuid/index/model/memoryTotalMiB/memoryUsedMiB/utilizationPercent/temperatureC及可选powerW/fanPercent。缺失基础指标拒绝，不按0处理。

使用 HMAC-SHA256 签名 `X-GPU-Sent-At + "\n" + X-GPU-Nonce + "\n" + 原始请求体`，签名放在 X-GPU-Signature；GET配置以空字节请求体签名。时间偏差最多120秒，nonce在3分钟内不可重复。接收端绑定服务器来源、登记设备与模拟场景代次，旧批次不能覆盖新数据。真实凭据只允许配置的GPU_REAL_SERVER_ID；超过90秒无新采样显示未知。

约束、异步确认与故障恢复见 [M5](M5.md)，未来真实接入见 [GPU_AGENT_SETUP.md](GPU_AGENT_SETUP.md)。

前端同源地址 `http://127.0.0.1:5174`；后端本机端口 18080。成功响应为资源对象，错误统一为 `{code, message, requestId, data}`，同时返回 HTTP 401/403/400/429/503 等真实状态，响应头携带 `X-Request-Id`。



## 系统配置：验证码邮箱

管理页面 `/admin/settings?tab=mail`；旧 `/admin/models` 跳转到模型标签页。下列接口均要求 ADMIN，写入还要求 Origin 与 CSRF。

| 方法 | 路径 | 内容 |
| --- | --- | --- |
| GET | `/api/admin/mail-profiles` | profiles、presets、mode（ENV/DATABASE/DISABLED）、encryptionReady；不返回授权码或密文 |
| POST | `/api/admin/mail-profiles` | 新增 `{name,provider,email,authorizationCode,host?,port?,security?}`，默认未启用；返回 `{id}` |
| PUT | `/api/admin/mail-profiles/{id}` | 编辑同上并带 revision；授权码留空保留，变更账号/服务器必须提供新值 |
| POST | `/api/admin/mail-profiles/{id}/activate` | `{enabled,revision}`；启用前真实 SMTP 连接与认证，成功才切换，失败保留原项 |
| POST | `/api/admin/mail-profiles/{id}/test` | `{revision}`；连接与认证，不发送邮件 |
| DELETE | `/api/admin/mail-profiles/{id}?revision=N` | 当前启用项不能删除，需先切换/停用 |

provider：`QQ / NETEASE_163 / NETEASE_126 / NETEASE_YEAH / CUSTOM`。预设使用服务器端固定 SMTP 参数并校验邮箱域名；CUSTOM 要求公开 SMTP 地址、1～65535 端口与 SSL/STARTTLS。新增必须提供授权码。revision 过期返回 409；授权失败返回通用 400，不转发厂商错误或秘密。

验证码接口不变；每次发送读取当前启用项。显式停用返回验证码发送 503，清除本次验证码与冷却键；密码登录正常。启用状态持久化，多实例即时读取。详见 [系统配置说明](SYSTEM_SETTINGS.md)。

## M4 当前新增协议

管理员模型配置的 `maxTokens` 接受正整数，默认 1536，无 4096 业务上限；原值传给兼容接口的 `max_tokens`。厂商模型的可用范围和平台每日 Token 预算独立生效。真实模型结果不按固定 18000/20000 字符截断。

| 方法 | 路径 | 权限 / 内容 |
| --- | --- | --- |
| GET / POST | `/api/admin/models` | ADMIN；脱敏列表 / 创建配置 |
| PUT / DELETE | `/api/admin/models/{id}` | ADMIN；版本校验编辑 / 删除；使用中拒绝修改 |
| POST | `/api/admin/models/{id}/activate` | ADMIN，`{enabled}`；按 CHAT/EMBEDDING 分别选择唯一配置 |
| POST | `/api/admin/models/{id}/test` | ADMIN；只测试厂商模型目录，不生成回答 |
| GET | `/api/ai/settings` | 当前公开模型名称/模式、Embedding 名称、问答日次数，无 API Key |
| GET | `/api/ai/documents?scope=private|public` | 当前允许的资料和实时索引状态，最多 200 条 |
| POST | `/api/documents/{id}/index` | 本人或公共管理员；Idempotency-Key，`{externalConsent}`，202 / 重送 200 |
| POST | `/api/ai/analyze` | 本人；问题 + 1–10 个文档 ID + externalConsent/mock；重型任务 |
| GET / POST | `/api/chat/conversations` | 本人会话列表 / 新建 |
| GET / DELETE | `/api/chat/conversations/{id}` | 本人历史 / 取消未完成任务并软删除 |
| POST | `/api/chat/messages` | `{conversationId,question,documentIds,externalConsent,mock}` + Idempotency-Key，独立问答额度 |
| POST | `/internal/ai/tasks/{id}/evidence` | Worker；运行版本/token、候选 chunk ID；再次查权威权限后返回证据 |
| POST | `/internal/ai/tasks/{id}/model-call` | Worker；运行版本/token；模型速率与 Token 预算预占 |
| GET | `/internal/ai/tasks/{id}/documents/{documentId}` | Worker；X-Task-Version / X-Task-Lease，必须为当前运行的索引源文件 |

模型配置字段：name、kind=CHAT/EMBEDDING、provider、baseUrl、model、apiKey、maxTokens、revision。列表只返回 hasKey/keyHint，不返回完整密钥或密文。provider 预设 DEEPSEEK / DASHSCOPE / SILICONFLOW / MOONSHOT / ZHIPU / OPENAI_COMPATIBLE / LOCAL；LOCAL 仅 Embedding。

Task 类型增加 INDEX_DOCUMENT / RAG_ANSWER / DOCUMENT_ANALYSIS，原 MOCK 仍可用。Summary 增 taskType/mock；Detail 增 citations/modelInfo。引用为 `{code,chunkId,documentId,revision,page,section,anchor,quote,title}`；page 来自解析，不采信模型自报页码。源变更/不可访问返回 410 SOURCE_CHANGED，其他用户和管理员读私有任务/会话仍 404。

**内部 Worker 协议现为 4**：`/start` 必须携带 X-Worker-Protocol: 4。旧 M3b/M4 Worker 必须升级并重启。finish 增 data（索引 sections/chunks、Markdown 解析版本或厂商 usage / 有限失败代码）；input/work 只在内部租约领取返回，包含短期执行所需服务配置，普通任务详情/管理员列表不暴露。

SSE 路径和游标沿用 M3b，真实 delta 在输出后持久化；重连不重发模型请求。新尝试重新生成时 reset 清除旧草稿。普通问答计 CHAT_TURN 流水，不使用 DAILY_TASK；索引/多文档分析仍使用后者。模型调用的频率/Token 预算独立保护。


## M3b 任务协议（历史基础，M4 覆盖新增项）

本节覆盖后文 M3a 历史任务协议中的状态和 Worker 参数；登录、用户资料与文档接口保持原约定。

| 方法 | 路径 | 权限 / 行为 |
| --- | --- | --- |
| POST | `/api/ai/tasks` | 本人，Idempotency-Key 8–80 位；确认事务成功才 202，重复同意图 200，内容冲突 409，额度耗尽 429；暂不可用 503 时意图可能已持久化 |
| GET | `/api/ai/tasks/{id}` | 本人；返回 `{task,prompt,result,mock,output,steps,attempts}`；他人/管理员 404 |
| POST | `/api/ai/tasks/{id}/retry` | 本人，`{runVersion}`；FAILED 且总尝试未耗尽，重复相同版本不重复安排；不再计日额度 |
| GET | `/api/ai/tasks/{id}/events` | 本人；SSE，Last-Event-ID 或 after 查询参数续接，格式 `123-0`；游标缺口返回 reset 快照 |
| GET | `/api/admin/ai/runtime` | 管理员；运行/排队/等待/待确认、Outbox、恢复次数、异常消息与 Worker 数，无私人内容 |
| GET | `/api/admin/ai/quotas` | 管理员；search（邮箱/昵称）、page、size≤50，返回用户额度配置和今日已用 |
| PATCH | `/api/admin/users/{id}/quota` | 管理员，`{dailyLimit:0..1000, concurrencyLimit:1..100}`；更新今日/未来配置、保留已用并审计 |
| GET | `/internal/ai/protocol` | Worker 专用凭据，M3b 返回 protocol=2，当前 M4 返回 protocol=4 与 leaseSeconds |
| POST | `/internal/ai/tasks/{id}/start` | Worker；`{workerId,attempt,dispatchVersion}`，返回 claimed/ack、运行版本/token/有效秒数、检查点及本人输入 |
| POST | `/internal/ai/tasks/{id}/progress` | Worker；`{workerId,runVersion,leaseToken,seq,progress,step,delta?}`；幂等保存并续租 |
| POST | `/internal/ai/tasks/{id}/finish` | Worker；`{workerId,runVersion,leaseToken,status,result?,retryable}`；提交结果或重试计划后 ack=true |
| POST | `/internal/ai/messages/dead` | Worker；`{messageId,reason}`，原因仅 INVALID_MESSAGE / MISSING_TASK；持久记录后可 ACK |

原有任务列表、额度查询、Worker 状态、本人取消和管理员取消路径继续使用。状态增加 CREATED（确认中）与 RETRY_WAIT（等待资源/重试），Summary 增加 attempt/maxAttempts/runVersion/nextRetryAt/leaseUntil/admitted/eventSeq。输入 scenario 支持 SUCCESS、FAIL、FAIL_ONCE、RETRY_EXHAUSTION；durationSeconds 仍为 1–30。

SSE 事件为 `snapshot / status / progress / delta / reset`；每帧包含 `task`，delta 另含 text，snapshot/reset 另含持久化 output/result。事件按任务序号递增；客户端先解析完整空行结尾的事件，再按 ID 去重。有限 256 条/7 天 Redis 回放窗口，缺失时快照恢复；初连 snapshot 不重放全部历史。连接限额返回 429，退出/禁用会关闭既有连接。关闭读取不取消任务。

Worker start 返回 claimed=false 时只能依据 ack 决定是否确认，不能自行把运行中任务视作完成。租约过期/旧运行回调可能返回 409 或已经持久关闭的 ack=true，均不再执行后续步骤。业务 API 的写请求仍要求 Cookie、Origin 和 CSRF；内部路径只允许服务凭据，不接受用户 Cookie 替代。

详细行为见 [M3b](M3B.md) 与 [测试指南](M3B_TESTING.md)。

## 基础接口

| 方法 | 路径 | 权限 / 返回 |
| --- | --- | --- |
| GET | `/actuator/health` | 公开；真实数据库、Redis、邮件服务健康状态 |
| GET | `/api/auth/csrf` | 公开；设置非 HttpOnly 的 `rh_csrf` Cookie |
| POST | `/api/auth/code` | `{email}`；发送本地邮件，成功 `{message}` |
| POST | `/api/auth/login` | 验证码 `{email, method:"CODE", code}`；密码 `{email, method:"PASSWORD", password}`；返回 UserView |
| PUT | `/api/me/password` | 已登录；`{newPassword,currentPassword?}`，已设密码时 currentPassword 必填；成功后所有会话失效 |
| POST | `/api/auth/logout` | 已登录；撤销当前会话，删除两个 Cookie |
| GET | `/api/me` | 已登录；返回 `{id,email,nickname,avatar,role,hasPassword}` |
| PATCH | `/api/me` | 已登录；`{nickname}`，更新自己的昵称并返回最新 UserView |
| POST | `/api/me/avatar` | 已登录；multipart/form-data 的 `file` 图片，更新本人头像并返回最新 UserView |
| DELETE | `/api/me/avatar` | 已登录；恢复默认头像，返回 avatar 为 null 的 UserView |
| GET | `/api/avatars/{uuid}.png` | 已登录；读取当前有效用户仍在使用的头像，返回 image/png |
| GET | `/api/admin/users?page=1&size=10` | ADMIN；返回 `{items,total,page,size}`，size 上限 50 |
| PATCH | `/api/admin/users/{id}/status` | ADMIN；`{enabled:true/false}`，只操作普通用户 |

角色输出 `USER / ADMIN`，数据库为 `0 / 1`；用户管理状态输出 `ENABLED / DISABLED`。不提供在线角色提升或个人资料角色修改接口；请求中的未定义字段（例如 role）直接返回 400。登录仅支持邮箱，密码登录不会自动注册。未提供 method 时兼容原验证码登录。密码错误与未知/禁用账号统一返回 400 / BAD_CREDENTIALS。

昵称最多 40 个字符，去除首尾空白，不允许控制字符；空字符串表示未设置，可通过 `{nickname:""}` 清空。`nickname` 缺失或为 null 返回 400；额外传入 id、email、role 等字段也返回 400。接口仅按当前会话身份更新自己的昵称，并记录 PROFILE_UPDATE 审计，不修改密码、角色、状态或撤销会话。

前端顶部、工作台、个人信息和用户列表统一优先展示非空昵称，否则显示完整注册邮箱。用户 ID 仅用于内部关联，不在个人信息中显示。Redis 会话不缓存昵称；后续 GET `/api/me` 读取最新用户资料，其他已登录设备刷新即可看到变更。Flyway V6 将旧版本自动生成的邮箱前缀昵称清空，保留其他昵称；新注册用户和新建管理员默认不设置昵称。

头像上传支持实际可解码的 JPEG / PNG（文件名 .jpg/.jpeg/.png），最大 5 MB，不再设置原图固定宽高或总像素上限。网页在浏览器中读取完整原图，用户可拖动选区、缩放、重置和查看实时圆形预览；保存时仅提交所选区域的 512 × 512 PNG，取消不上传。后端独立验证格式和大小并重新编码；兼容直接提交原图的客户端时，默认选取中心正方形，通过 ImageReadParam 的选区和子采样将解码结果控制在不超过 1024 × 1024，然后输出 512 × 512 PNG，不整体解码大图，不保存原文件名或元数据。非法、空、损坏、伪装或超过字节限制的图片返回 400 / BAD_AVATAR；超过全局 multipart 限制返回 413；文件写入失败返回 503。

`avatar` 是本平台同源版本化地址或 null；管理员用户列表现也返回可空 avatar 字段。上传与恢复默认不接受目标用户身份，只按当前会话操作本人，角色/邮箱/昵称/密码和 auth_version 保持不变，分别记录 AVATAR_UPDATE / AVATAR_REMOVE。写操作仍需 Origin 与 CSRF；FormData 的 Content-Type 由浏览器生成，不能手工省略 boundary。

图片读取不允许匿名访问，不存在、已替换、已删除或所属账号被禁用的头像返回 404；响应使用 no-store / nosniff。先写唯一文件，再通过行锁与数据库事务切换引用；回滚清理新文件，提交后清理旧文件，避免并发更换时误删。其他已登录设备刷新 GET `/api/me` 后看到最新头像。

## Cookie 与 CSRF 调用顺序

1. GET `/api/auth/csrf`，保存返回的 Cookie。
2. 所有 POST/PATCH 等写请求发送 `Origin: http://127.0.0.1:5174`，请求头 `X-CSRF-Token` 值取 `rh_csrf` Cookie。前端 api 模块自动完成这两步。
3. 登录成功后 Cookie 轮换；后续从新 `rh_csrf` 值读取 token。`rh_session` 由浏览器携带，JavaScript 无法读取。
4. 后端校验 Cookie/header 双提交；已登录写请求再与 Redis 会话中的 token 比较。

curl 示例（Cookie 中会包含会话凭据，只用于本机）：

```bash
curl -c /tmp/rh-cookie http://127.0.0.1:18080/api/auth/csrf
csrf=$(awk '$6 == "rh_csrf" { print $7 }' /tmp/rh-cookie)
curl -b /tmp/rh-cookie -c /tmp/rh-cookie \
  -H 'Origin: http://127.0.0.1:5174' -H "X-CSRF-Token: $csrf" \
  -H 'Content-Type: application/json' \
  -d '{"email":"you@example.org"}' http://127.0.0.1:18080/api/auth/code
```

不接收 Bearer/JWT；退出、禁用、绝对期限到达后旧 Cookie 无效。未登录管理接口 401，普通用户访问管理接口 403，验证码错误/过期/禁用统一 400，频控 429，数据或邮件服务不可用 503。不存在的路径保留标准 404，不实现后续阶段空壳 API。

密码首次设置与 SMTP 详细配置见 [登录扩展说明](AUTH_UPDATE.md)。

## 保持登录 7 天

两种登录请求均可附带 `rememberMe: true/false`。前端默认勾选并显式传 true；旧客户端省略字段时按 false 处理，保持原 30 分钟规则。

- true：会话 Hash 存储 rememberMe=true，Redis TTL 和两个 Cookie 均使用固定 7 天截止时间；访问只使用剩余期限，不延长截止时间。
- false：会话闲置 30 分钟过期，访问续期至最多 30 分钟；绝对期限仍不超过 7 天。
- Hash 未包含该字段的旧会话按普通会话处理。
- 退出删除当前会话；改密撤销全部会话；禁用仍通过权威用户状态与 auth_version 立即拒绝访问。

例如密码登录请求：`{email, method:"PASSWORD", password, rememberMe:true}`。用户填写的保持登录选项决定当前设备会话，不改变用户的角色或其他设备选择。

## M2 文档 API

文档上传、元数据、鉴权内容、收藏和公共管理接口详见 [M2 接口与存储说明](M2.md)。上传返回已上传的真实文档，不返回尚未实现的索引任务；当前 indexStatus 为 NOT_INDEXED。

M2 标签选项：`GET /api/documents/tags?scope=private/public` 和 `GET /api/admin/documents/tags`，返回去重标签数组，范围与对应文档库权限保持一致，覆盖全部分页。

## M3a 任务 API

接口、DTO、幂等规则和 Worker 回调详见 [M3a API](M3A.md#api)。本人接口为 `/api/ai/tasks`、`/api/ai/quota`，管理视图为 `/api/admin/tasks`。创建使用 `Idempotency-Key` 和既有 Cookie/CSRF；新任务 202，重复 200，改内容复用 key 409，额度不足 429。详情返回 `{task,prompt,result,mock:true}`；他人详情包括管理员均 404。管理员分页不返回私人标题/输入/结果。

`/internal/ai/tasks/{id}/start|progress|finish` 只接受独立 `X-Worker-Token`，不使用用户 Cookie，不向前端暴露该凭据。M3a 不提供 `/retry`、`/events` 或用户级配额调整接口；主动使用相同内容新建是新意图、新任务和一次新计次。

M4 结构化 RAG v2：Worker 的索引 finish 数据同时包含 `sections` 和带 `parentId` 的 `chunks`；旧协议不能领取工作。`evidence` 最多接受 64 个候选 ID，去重后最多 48 个父级证据，返回完整页/章节正文与父级页码。任务详情 `modelInfo.retrieval` 返回 `providedDocuments / selectedDocuments / providedSections / providedCharacters / systemReply`，表示实际提供给生成器的覆盖，最终 `citations` 仅保留回答中实际使用且通过权限校验的引用。`mode=SYSTEM` 为仅根据当前已选元数据生成的资料范围提示，不调用外部模型。

Markdown 解析版本 3：索引完成回调需携带 `markdownVersion=3`，`sourceComplete/sourceCharacters/sourceSections` 保存原文完整性校验信息；文档清单的 `indexInfo` 返回相应诊断。任务详情的 `modelInfo.retrieval` 新增 `totalSections/complete`，表示实际发送至生成器的上下文覆盖；Markdown 引用仍定位命中的子节锚点，而正文证据为所属上下文。
