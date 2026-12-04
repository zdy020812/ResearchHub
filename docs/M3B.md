# M3b 可靠任务调度交付说明

交付日期：2026-12-04（Asia/Shanghai）。当前仍为本地 mock Worker；本阶段完善可靠性，不包含 M4 模型、RAG、真实 token 输出、GPU 或社区。

## 从提交到执行

1. Java 以独立 SQL 事务创建 `CREATED` 意图，绑定用户、幂等 key 与规范化输入摘要。
2. Lua 只预扣当日额度并记录 reservation；不再直接 XADD。SQL 确认事务写入 `QUEUED`、唯一扣减流水、TASK/EVENT Outbox 与审计，提交后才返回 202。相同 key/相同内容返回 200 和原任务；改内容返回 409。
3. 唯一的 TASK Outbox 发布器向 Stream 写 `taskId / attempt / dispatchVersion / eventId`，不传私人输入或结果。发布后、标记 SENT 前崩溃，依靠事件发布标识去重；即使消息重复，领取仍校验持久任务与运行版本。
4. Worker 用消费组领取消息，经 Java 内部鉴权接口申请运行租约。SQL 确认与 Lua 全局/用户槽位同时约束运行；不足时先保存等待计划再 ACK，等待不增加尝试次数。
5. Worker 周期提交进度与顺序号，Java 续租、保存检查点、单调进度和有限输出。Worker 的本地截止时间从发起请求时计算，预留余量；失去消息所有权或不能续租即停止后续模拟步骤。
6. 完成结果或重试计划先提交 MySQL，再允许 ACK。永久失败保留尝试/审计；非法或找不到任务的消息先写 `ai_dead_message` 再 ACK。ACK 与 PEL 所有权在 Lua 中一并检查，旧消费者不能确认别人的消息。

`CREATED → QUEUED → RUNNING → SUCCEEDED / FAILED / CANCELLED`；暂时失败或资源不足进入 `RETRY_WAIT`。运行中的取消先变成 `CANCEL_REQUESTED`；若 Worker 已失联，租约扫描最终将其置为 `CANCELLED`。所有终态不接受迟到结果覆盖。

## 配额、租约与重试

- 默认每日 20 次，Asia/Shanghai 零点切日。**受理计一次，失败/取消不退还；同一任务重试不再次计次**。明确新建的任务使用新 key 并重新计次。
- 默认全局最多 4 项、每用户 2 项同时运行。每个 Python 进程串行执行，多开 Worker 才能利用多个槽位。模拟执行时间和本机测试吞吐不代表模型性能。
- 默认租约 12 秒；Worker 约每 0.4 秒续租。`workerId + runVersion + 随机 leaseToken` 隔离旧进程；即使相同 workerId 复用，旧 token 也不能提交或归还新租约。
- 默认最多 **3 次总尝试**，包含初次、自动及人工重试。自动重试使用指数等待加小幅抖动；资源等待不消耗次数。人工重试带当前 runVersion，重复请求不会重复安排。
- `SUCCESS` 正常完成；`FAIL` 永久模拟失败，可在剩余次数内人工重试；`FAIL_ONCE` 首次暂时失败后恢复；`RETRY_EXHAUSTION` 持续暂时失败，到第 3 次停止。
- 管理员在“任务运维 → 用户任务额度配置”调整用户每日次数和运行上限，立即影响今日及后续日期，记录审计。调低额度不清零已用次数；设为 0 暂停新任务。现有任务继续执行；调低并发不杀死现有任务，后续领取等待存量下降。

## 跨存储恢复

MySQL 是任务、额度流水、尝试、检查点和最终结果的权威事实。Redis 不是与 MySQL 组成的分布式事务。

- Redis 已预扣、SQL 确认失败：API 返回 503，意图保留 `CREATED`，前端可用原 key 重送，后台也会扫描确认。reservation 不导致第二次扣减；超过一天仍未确认的意图关闭。一个用户的错误额度 Key 不阻塞其他意图的补偿。
- SQL 已提交、Redis 暂不可用：Outbox 保持 PENDING 重投，任务不会退回成不存在；不要人工删除任务或重新发新 key 来“重试响应”。
- Worker 领取后退出：`XPENDING/XAUTOCLAIM` 接管未确认消息；已开始执行的租约过期后由持久重试计划恢复，沿用检查点。领取前退出仍保持排队。
- Redis 的 epoch 或队列丢失：Java 在命名空间级 SQL 控制行锁内重建额度、有效租约及 QUEUED 投递，最后才开放 ready epoch；使用持久扣减流水恢复剩余额度，绝不无条件恢复满额。
- 个别队列消息丢失：补偿扫描校验持久的 messageId，生成新的 dispatchVersion 和 Outbox。任务队列不做自动 MAXLEN 裁剪，避免删掉仍需恢复的消息。

SQL 控制行只覆盖短的确认、领取、续租、状态更新及恢复窗口，不覆盖模拟执行时长。采用数据库行锁是为了多 Java 实例共用栅栏，避免仅用 JVM 锁或在 Redis 丢失时失去保护。当前是教学规模的串行控制面，尚未提供大规模吞吐或严格公平调度保证。真正外部模型/工具操作的副作用幂等需要 M4 按调用方能力设计；当前不宣称外部操作 exactly-once。

原 V1–V7 迁移保留；V8 新增运行、Outbox、事件、尝试、步骤、用户额度及异常消息表。升级时先停止旧 M3a Worker，再启动新版 Java、等待健康检查、启动新版 Worker；旧协议会被拒绝。已有 M3a 运行任务由迁移进入恢复等待；已请求取消的旧任务转为取消。禁止旧新 Worker 混跑。

## SSE 与页面体验

任务详情用同源 Fetch 流订阅 `status / progress / delta / snapshot / reset`，显示状态、尝试次数、有限执行记录和最终结果；列表仍低频刷新。增量是 mock 步骤记录，不是真实模型 token。

- 解析器使用流式 TextDecoder 和完整事件边界，支持汉字、emoji、CR/LF/CRLF 跨字节分片。
- 断线自动退避重连，使用 Last-Event-ID 续接并按 ID 去重；详情已更新到更高版本时，旧事件不重复追加输出。重连只发 GET，不创建或取消任务。
- 每任务 Redis 事件流最多 256 条、TTL 7 天；事件在 SQL 与状态同事务记录。窗口不足时 reset 到持久化快照，最终结果始终可从详情查询。SQL 事件/任务尚无自动归档策略，后续按实际容量设计。
- 初连直接给当前 snapshot；回放完成后终态连接关闭。服务端每 10 秒心跳、连接 60 秒后自然续接，断开后释放资源；每用户最多 4 条、全局最多 64 条实时连接。
- 长连接仍持续核验会话与用户状态；退出、禁用或会话失效会关闭读取。本人详情与事件对其他用户和管理员均返回 404；管理员仅有运行元数据、取消及额度配置权限。
- 关闭抽屉/浏览器仅停止订阅，后台继续；真正取消必须显式 POST。重连期间低频详情读取兜底，刷新页面能恢复结果。

Nginx 示例已关闭 API 代理缓冲并延长读取超时；本机通过 Vite 代理验证，未运行 Docker/Nginx 容器。

## 配置与文件

| 变量 | 默认值 |
| --- | --- |
| AI_DAILY_TASK_LIMIT / AI_TIMEZONE | 20 / Asia/Shanghai |
| AI_GLOBAL_CONCURRENCY / AI_USER_CONCURRENCY | 4 / 2 |
| AI_LEASE_SECONDS / AI_MAX_ATTEMPTS | 12 / 3 |
| AI_RETRY_SECONDS / AI_SLOT_WAIT_SECONDS | 2 / 2 |
| AI_MAINTENANCE_ENABLED | true；正式使用不要关闭 |
| AI_CLAIM_IDLE_MS（Worker） | 20000；实际不小于服务端租约 + 1000ms |

复用 `.env` 中现有数据库及 Worker 凭据；不需要增加模型或邮箱配置。`AI_ENABLE_TEST_FAULTS` 与 `AI_TEST_FAULT` 仅供隔离验收脚本使用，正常命名空间拒绝启动故障模式。

主要代码：`backend/.../aitask/TaskService.java`（状态与补偿）、`TaskRuntime.java`（栅栏/Redis 镜像）、`TaskOutbox.java`（唯一发布器）、`TaskEvents.java`（回放）、`redis/*.lua`（原子操作）、`ai-service/worker.py`、`frontend/src/tasks/TaskDetails.tsx` 与 `sse.ts`。关键 Java/Redis 逻辑包含中文注释。

启动和逐步测试见 [M3b 自测指南](M3B_TESTING.md)，原始验收结果见 [M3B_RESULTS.json](M3B_RESULTS.json)，累计结果见 [测试报告](TEST_REPORT.md)。
