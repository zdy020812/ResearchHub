# M3a 自行测试指南

> 本文为 M3a 历史交付记录；当前运行版本已升级 M3b。请按 [M3b 自测指南](M3B_TESTING.md) 操作，现行可靠性方案见 [M3b](M3B.md)。


更新：2026-12-03（Asia/Shanghai）。测试入口：[任务中心](http://127.0.0.1:5174/tasks)、[管理员任务运维](http://127.0.0.1:5174/admin/tasks)。

## 1. 启动

当前本机已配置 Worker 凭据。服务已经在线时直接测试，不需要再启动同一个端口或重复启动 Worker。以后重新启动时，在项目根目录分别使用三个终端：

```bash
# 首次安装 Worker 依赖与生成本机凭据，只需做一次；不会安装或启动 MySQL/Redis
./scripts/worker.sh setup

# 终端一：后端；首次生成凭据后，需要重新启动本项目后端
./scripts/backend.sh run

# 终端二：前端
./scripts/frontend.sh run dev

# 终端三：等后端就绪后启动模拟 Worker
./scripts/worker.sh run
```

访问任务中心，看到“模拟服务在线”。只操作本项目的启动终端，MySQL 与 Redis 继续复用已有服务。保持登录功能沿用原有配置。

## 2. 正常完成与刷新恢复

1. 点击“创建任务”，填一个标题和输入，场景选“正常完成”，时长设为 3 秒，提交。
2. 预期看到“排队中 / 执行中”，进度变化后“已完成”，下方出现“模拟任务结果”。执行很快时可能看不到短暂的排队状态。
3. 关闭详情并刷新页面，再点击该任务标题：输入、结果与终态仍存在。
4. 当日“已用次数”增加 1，“剩余次数”减少 1。数据约每 1–2 秒刷新。

本阶段的结果是本地演示输出，不是对论文的真实分析，不产生模型费用。

## 3. 失败与主动再执行

1. 创建一项“模拟失败”、时长 1–3 秒的任务。
2. 预期状态变为“失败”，看到模拟失败说明；不显示伪造的成功结果。
3. 点击“用相同内容新建”，检查输入已填入；把场景改为“正常完成”再提交。
4. 预期创建**不同任务编号**，另计 1 次额度，旧失败记录保留。这是新的提交意图；自动重试与同一任务的 attempt 重试在 M3b 实现。

## 4. 排队和取消

1. 提交一个时长 15 秒的正常任务 A。
2. 关闭详情，立即再提交时长 3 秒的任务 B。默认只有一个 Worker，B 会排队。
3. 取消 B：预期立即“已取消”，不会生成结果。
4. 回到执行中的 A，点击“取消任务”并确认：预期先“取消中”，健康 Worker 通常在下一次进度检查后变为“已取消”。
5. A、B 都各计 1 次，不退款。已完成/已取消/失败的任务不会被迟到回调改成其他终态。

## 5. 验证“同一次提交只扣一次”

页面内网络失败后点击“重试提交”会沿用同一 key；自动浏览器测试已覆盖“后端受理但浏览器没收到响应”的情况。

要亲自观察 API 幂等，先确认剩余额度至少为 1，然后在**已登录的前端页面**打开浏览器开发者工具 Console，执行：

```javascript
(async () => {
  const csrf = document.cookie.split('; ').find(v => v.startsWith('rh_csrf='))?.split('=')[1];
  const key = crypto.randomUUID();
  const input = { title: '幂等测试', prompt: '这是本人手动创建的测试任务', scenario: 'SUCCESS', durationSeconds: 3 };
  const send = async () => {
    const response = await fetch('/api/ai/tasks', {
      method: 'POST', credentials: 'same-origin',
      headers: { 'Content-Type': 'application/json', 'X-CSRF-Token': csrf, 'Idempotency-Key': key },
      body: JSON.stringify(input)
    });
    return { status: response.status, body: await response.json() };
  };
  const first = await send(), second = await send();
  console.table([first, second].map(x => ({ status: x.status, taskId: x.body.task?.id, replayed: x.body.replayed })));
  console.assert(first.body.task?.id && first.body.task.id === second.body.task?.id, '应为同一任务');
})();
```

预期：第一次 202，第二次 200，两次 taskId 相同，页面只增加一个任务，只扣一次。每重新运行一次整段代码都会生成新 key，因此每次整段运行是一个新任务。

## 6. 100 并发竞争 20 次额度

推荐直接执行已经提供的验收脚本，**无需消耗你本人账号的 20 次额度**：

```bash
./scripts/backend.sh package
./scripts/worker.sh acceptance
```

脚本自动创建临时账号、临时后端和临时 Worker，使用同一个 researchhub 库与 Redis DB 6 的独立随机前缀。结束后只清理这些临时数据，不发送邮件、不改已有账号、不重启数据库。

预期输出：

```text
PASS: 100 并发 → 20 受理 / 80 额度拒绝；任务/流水/Stream 各 20；重复提交同 ID
PASS: Python Worker 实际执行、结果持久化、模拟失败、排队/运行取消、ACK、重复消息、停机前未领取任务重启后执行、权限隔离
```

原始结果写入 `docs/M3A_RESULTS.json`，临时进程日志在忽略 Git 的 `.run/m3a-acceptance.log`。这是一次功能竞争实验，不代表真实 LLM 性能或持续吞吐。

## 7. 权限与管理员

1. 普通用户直接访问 `/admin/tasks`，预期“无管理权限”；后端管理 API 返回 403。
2. 用现有管理员登录“任务运维”：能看到运行元数据，能取消异常任务，但看不到其他人的任务标题、输入和结果。
3. 管理员访问自己的“任务中心”，只显示管理员自己创建的私人任务。
4. 用另一个用户（包括管理员）的会话读取别人的 `/api/ai/tasks/{id}`，预期 404。任务 ID 不是访问凭据。

## 8. Worker 未运行时的排队

先等待当前任务结束，再在 Worker 终端 Ctrl+C，其他两个终端保持运行。约 15 秒后页面显示模拟服务离线。此时提交任务，任务保持排队；重新运行 `./scripts/worker.sh run` 后，尚未领取的新消息会被执行。

本阶段不自动接管被强杀 Worker 的 PEL/RUNNING 任务，也没有 Outbox、运行租约、自动重试或 SSE。启动前未领取任务的执行，与崩溃后的消费恢复是两回事；后者是 M3b 的验收内容。关键额度 Key 丢失时会拒绝新准入，M3a 不提供自动重建。

## 9. 一键回归与常见排查

```bash
./scripts/backend.sh test             # 50 项，含 100 个相同 key 的并发测试
./scripts/worker.sh test              # 6 项 Python 单元测试
./scripts/frontend.sh run typecheck
./scripts/frontend.sh run build
# build 完成后再运行浏览器测试，避免开发服务器因资源复制而刷新页面
./scripts/frontend.sh run test:m3a     # 前后端和主 Worker 均已启动；临时账号，不发邮件
```

- 一直排队：确认 Worker 终端还在运行、后端已经就绪，查看本机 Worker 日志；前端显示的在线状态有 15 秒心跳窗口。
- 服务鉴权失败：执行过首次 setup 后，要重启后端；后端与 Worker 必须读取同一份本机 `.env`，不要把服务凭据填进前端。
- 429：今日额度已用完；重复原 key 仍能返回原任务，但新意图要等下一个额度日。
- 同 key 改内容 409：这是幂等保护；主动重新执行请创建新任务。
- 输入了论文问题但结果只是演示：M3a 验收调度工程；文档解析、检索和真实模型接入属于 M4。
