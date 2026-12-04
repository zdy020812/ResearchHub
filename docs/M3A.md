# M3a：配额准入与模拟任务中心

> 本文为 M3a 历史交付记录；当前运行版本已升级 M3b。请按 [M3b 自测指南](M3B_TESTING.md) 操作，现行可靠性方案见 [M3b](M3B.md)。


更新：2026-12-03（Asia/Shanghai）。本次只交付 M3a 单 Redis 教学版，未进入 M3b/M4。

## 已实现

- `/tasks`：创建模拟任务、每日额度、状态筛选、分页、详情、进度、取消、失败提示、结果阅读和刷新恢复。前端每 1–2 秒读取真实接口状态；关闭页面不取消后台任务。
- 创建场景为“正常完成 / 模拟失败”，时长 1–30 秒。Python 只生成明确标记的演示 Markdown，不调用模型、不读取论文、不执行输入中的命令。
- `/admin/tasks`：所有任务运行元数据与运维取消；只显示任务编号、提交者、状态、进度、时间等，不返回他人的标题、提示词或结果。管理员自己的私人任务仍在 `/tasks` 中查看。
- 本人任务权限、CSRF/Origin、Worker 独立凭据、状态 CAS、单调进度、重复回调与终态不可覆盖。
- 按北京时间 00:00 切日，默认每日受理 20 项。受理即计次，失败/取消不退还；同一提交标识重送不重复扣减。
- MySQL V7 新增 `ai_task`、`ai_quota_day`、`quota_ledger` 和任务审计索引，保留 V1–V6 校验和。使用原 `researchhub` 与 Redis DB 6。

## 教学版处理链路

1. Java 鉴权并验证输入，在 MySQL 事务中暂存 QUEUED 行，`(user_id,idempotency_key)` 唯一。
2. Lua 在一次执行中检查幂等与额度、预扣次数并 XADD。Stream 只有 taskId/attempt，不含私人内容。
3. 同一 MySQL 事务记录扣减流水和审计；提交后才返回 202。重复意图返回 200 和同一任务 ID；相同 key 改内容返回 409。
4. Python `XREADGROUP` 领取任务，通过独立服务凭据请求 Java 认领。Java 锁定任务行；消息早于业务事务提交时会等待，避免读取未提交输入。
5. Worker 定期提交进度，最终提交成功/失败/取消。Java 校验状态、workerId/runVersion 并保存结果，然后 Worker XACK。

MySQL 唯一约束保证长期幂等，Redis 幂等 Key 过期也不会再创建业务任务。前端提交遇到网络错误，保持同一 key 重送；主动“用相同内容新建”生成新 key，并另计一次。

状态：`QUEUED → RUNNING → SUCCEEDED / FAILED`；排队取消直接 `CANCELLED`，运行取消先 `CANCEL_REQUESTED`，健康 Worker 下一次回调后保存 `CANCELLED`。终态与重复取消均幂等。失败演示保存 `MOCK_FAILURE`，不把执行失败混同 HTTP 创建失败。

## 配额与 Redis

| Key（实际统一添加配置前缀） | 类型 / 用途 |
| --- | --- |
| `ai:quota:{userId}:{day}` | String，剩余次数；到当日结束后再保留 7 天 |
| `ai:idem:{userId}:{keyHash}` | String，taskId，24 小时；MySQL 长期唯一约束兜底 |
| `stream:ai:tasks` | Stream，taskId/attempt；不自动裁剪，不放输入/输出 |
| `ai:worker:heartbeat` | String，15 秒 TTL；至少一个模拟 Worker 最近在线 |

消费组为 `{prefix}ai-workers`，每个 Worker 用随机 consumer 标识。默认一个 Worker 串行处理，本阶段未实现跨进程运行槽位。

`ai_quota_day` 在当天首次成功受理时固定额度。调整 `AI_DAILY_TASK_LIMIT` 并重启后端，不改变已固定的当天额度；新额度日采用新默认值。M3a 不提供用户级额度调整 API。

Lua 先校验参数和 Key 类型，通过 pcall 处理写失败；MySQL 正常异常回滚时执行幂等撤销脚本，只退还本次预扣并清理本次消息。若数据库已有扣减流水而对应额度 Key 丢失，暂停新准入并提示核对，绝不默认为满额。

**这不是跨 MySQL/Redis 的原子事务。** 在 Lua 成功后进程被强杀、Redis 丢数据等情况下，本阶段没有持久补偿扫描。Outbox、任务意图、运行租约、自动重试、XAUTOCLAIM/PEL 自动恢复、SSE 回放、额度自动重建和全局/用户并发上限均留待 M3b。没有同时保留另一个 XADD 生产者。

## API

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/ai/tasks` | `{title,prompt,scenario?,durationSeconds?}`，必须有 `Idempotency-Key`；新受理 202，重复 200 |
| GET | `/api/ai/tasks?status=&page=1&size=12` | 本人的任务摘要，size 最大 50 |
| GET | `/api/ai/tasks/{id}` | 本人 `{task,prompt,result,mock:true}`；其他人（含管理员）404 |
| POST | `/api/ai/tasks/{id}/cancel` | 本人取消，返回当前摘要 |
| GET | `/api/ai/quota` | 当天 limit/used/remaining、切日时间、available 与计次规则 |
| GET | `/api/ai/worker-status` | 模拟服务近期在线状态，心跳最长约 15 秒延迟 |
| GET | `/api/admin/tasks` | 管理员运行元数据分页；不含私人字段 |
| POST | `/api/admin/tasks/{id}/cancel` | 管理员取消并记录审计，只返回运维元数据 |
| POST | `/internal/ai/tasks/{id}/start` | 独立 `X-Worker-Token`；`{workerId}`，认领后才返回输入 |
| POST | `/internal/ai/tasks/{id}/progress` | `{workerId,runVersion,progress,step}`，进度 0–99 |
| POST | `/internal/ai/tasks/{id}/finish` | `{workerId,runVersion,status,result?}`，保存终态 |

标题最多 120、输入最多 4000 字符；场景 SUCCESS/FAIL，默认 SUCCESS；时长默认 8 秒。key 为 8–80 位字母、数字、下划线或连字符。未知字段返回 400；额度不足 429；关键状态不可用 503；同 key 改内容 409。

Worker 不使用用户 Cookie，不直接连接 MySQL。凭据在本机 `.env` 自动生成且不输出；默认只连接本机业务回调地址。没有第三种用户角色。日志只记 taskId/状态，不记录输入、结果或服务凭据。

## 启动与验收

新组件使用已有 Python 3.13.9（要求 3.11+）、独立 venv 和精确锁定的 redis-py 8.2.0，无需安装新数据库。

```bash
./scripts/worker.sh setup          # 首次：创建 venv、安装依赖、生成本机服务凭据
./scripts/backend.sh run          # 配置凭据后启动/重启后端，等待就绪
./scripts/frontend.sh run dev
./scripts/worker.sh run            # 第三个终端；后端就绪后启动
```

M3a 以宿主机运行验收；本机无 Docker，未验收 Worker 容器。原可选容器配置的验收记录仍止于 M2。

详细自行测试步骤、幂等控制台示例与自动测试命令见 [M3a 测试指南](M3A_TESTING.md)。并发验收原始数据见 [M3A_RESULTS.json](M3A_RESULTS.json)。

## 实际验证

- 后端 50 项 JUnit 通过（原有 38 + M3a 12），含 100 个不同意图竞争 20 次额度、100 个相同意图仅 1 条任务/流水、跨日、Redis 类型错误、额度丢失、正常 SQL 回滚、状态机、隐私与内部鉴权。
- Python 6 项单元测试通过；独立临时后端 + Python Worker 的真实验收通过：20/100 无超发、重复请求、成功/失败、排队/运行取消、ACK、重复消息、启动前未领取任务的后续执行和权限隔离。
- 真实 Chrome 验证网络响应丢失后同 key 重试、结果/失败/取消、新意图、刷新恢复、筛选、手机布局、管理员元数据与运维取消。最终结果见 [测试报告](TEST_REPORT.md)。

参考：[Redis XREADGROUP](https://redis.io/docs/latest/commands/xreadgroup/)、[Redis Lua API](https://redis.io/docs/latest/develop/programmability/lua-api/)、[redis-py 8.2.0](https://pypi.org/project/redis/8.2.0/)。实现只使用兼容基线的命令，没有依赖 Redis 8.10 新命令。
