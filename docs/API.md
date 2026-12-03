# ResearchHub API（M0 / M1 / M2 / M3a）

前端同源地址 `http://127.0.0.1:5174`；后端本机端口 18080。成功响应为资源对象，错误统一为 `{code, message, requestId, data}`，同时返回 HTTP 401/403/400/429/503 等真实状态，响应头携带 `X-Request-Id`。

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
