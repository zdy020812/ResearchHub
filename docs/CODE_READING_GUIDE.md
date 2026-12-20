# 从一个请求开始读 ResearchHub

这份导读配合源码中的中文注释使用。先读通一个功能，再扩展到相邻模块，不必按文件名顺序把整个项目一次看完。

## 1. 先认识一条请求链

```mermaid
flowchart LR
  UI[React 页面] --> API[frontend/src/api.ts]
  API --> Filter[RequestFilter 请求过滤]
  Filter --> Web[WebConfig 身份拦截]
  Web --> Controller[Controller 接收请求]
  Controller --> Service[Service 业务规则]
  Service --> DB[Repository / Mapper / JDBC]
  DB --> SQL[(MySQL)]
  Service --> Redis[(Redis)]
```

拿“改昵称”举例：

1. [main.tsx](../frontend/src/main.tsx) 中的 `Profile → saveNickname` 收集输入。
2. [api.ts](../frontend/src/api.ts) 发送 `PATCH /api/me`，携带 Cookie 和 CSRF 头。
3. [RequestFilter](../backend/src/main/java/com/researchhub/common/RequestFilter.java) 检查写入请求来源与 CSRF 配对，并创建 requestId。
4. [WebConfig](../backend/src/main/java/com/researchhub/config/WebConfig.java) 调用认证服务，身份来自有效会话。
5. [AuthController.profile](../backend/src/main/java/com/researchhub/auth/AuthController.java) 绑定请求字段并调用 Service。
6. [AuthService.updateNickname](../backend/src/main/java/com/researchhub/auth/AuthService.java) 校验昵称，只更新当前账号允许修改的字段，并记审计。
7. Controller 返回安全的 `UserView`，前端更新用户展示。

调试时可以沿着这些位置打断点。每到一个方法，问：输入从哪来、检查了什么、改变了什么、结果交给谁？

## 2. 初学者常见语法和框架词汇

| 代码写法 | 在本项目中的含义 |
| --- | --- |
| `@SpringBootApplication` | 启用启动配置和组件扫描，入口是 `ResearchHubApplication.main` |
| `@RestController` | 声明处理 HTTP 的组件，方法返回对象通常序列化为 JSON |
| `@Service` / `@Component` | 让 Spring 创建并管理对象；构造器注入协作对象 |
| `private final X x` | 持有一个依赖引用，构造完成后不再替换这个引用；不表示 X 内部永远不变 |
| `@GetMapping` / `@PostMapping` | 把路径与 HTTP 方法映射到 Java 方法 |
| `@RequestBody` | 把 JSON 请求体转换成 Java 对象 |
| `@PathVariable` / `@RequestParam` | 分别读取路径变量和查询参数 |
| `@Valid` / `@NotBlank` / `@Size` | 检查声明的字段约束；跨字段和业务规则仍需 Service 判断 |
| `record` | 简洁的不可变数据载体，自动生成构造器、访问方法等；`value.id()` 读取其分量 |
| `Map<String,Object>` | 字段值类型不统一的映射；读取后要按协议转换类型，不能随意强转 |
| `List<T>` | 同类元素的有序列表；`T` 是泛型参数 |
| `Optional` | 显式表达可能没有值的结果，注意 `orElse` 与 `orElseThrow` 的不同 |
| `stream().map(...).toList()` | 将集合逐项转换，最终收集成新列表 |
| `()->...` | Lambda，把一段工作作为参数传给事务、回调或集合函数 |
| `@Transactional` | Spring 代理管理的数据库事务边界；异常回滚规则取决于事务配置，不覆盖磁盘和 Redis |
| `TransactionTemplate.execute(...)` | 显式以回调划定数据库事务边界 |
| `FOR UPDATE` | 事务中对查询到的行加锁，使竞争同一资源的修改有序执行 |
| `revision` / `expectedVersion` | 客户端提交“我看到的版本”，服务端比较后拒绝过期页面覆盖 |
| `Idempotency-Key` | 一次操作的标识；响应丢失重试沿用它，新意图用新键 |
| `@Scheduled` | 定时维护入口；可能重复处理同一事实，因此还需要幂等与状态判断 |

## 3. 推荐阅读顺序

### 第一步：登录与权限

读 [User](../backend/src/main/java/com/researchhub/user/User.java)、[UserMapper](../backend/src/main/java/com/researchhub/user/UserMapper.java)，了解用户事实；再读 `AuthController → AuthService → Passwords`。

验证码登录走 `sendCode → login → createSession`，密码登录走 `loginPassword → createSession`。登录成功后，浏览器保存 Cookie，Redis 保存会话。后续请求再通过 `authenticate` 检查身份，不是前端记住用户就永久有效。

重点分清四件事：用户ID、原始会话令牌、令牌摘要、CSRF令牌。用户ID不是秘密凭据，密码摘要不是可恢复的明文；退出、停用和改密会影响会话有效性。

### 第二步：资料库的增删改查

读 [DocumentController](../backend/src/main/java/com/researchhub/document/DocumentController.java) → [DocumentService](../backend/src/main/java/com/researchhub/document/DocumentService.java) → [DocumentRepository](../backend/src/main/java/com/researchhub/document/DocumentRepository.java)。

Repository 的 SQL 解释“数据怎么读写”，Service 解释“谁在什么条件下可以读写”。前端控制按钮是否显示有助于使用体验，真正的授权仍在服务端。

接着看 `DocumentStorage` 与 `DocumentCache`。上传涉及文件和数据库两种资源：数据库回滚不会自动删除文件，因此事务回调和持久清理意图需要配合。缓存失效也有类似的提交顺序问题。

### 第三步：社区与定位打卡

读 [CommunityService](../backend/src/main/java/com/researchhub/community/CommunityService.java)，从 `create → attachImages → detail` 理解发帖与权限，再读点赞、评论和关注。

读 [AttendanceService](../backend/src/main/java/com/researchhub/community/AttendanceService.java) 的 `punch`：幂等检查 → 锁定版本 → 校验定位 → 检查当前时段 → 写事件 → 推进版本 → 返回汇总。

“同一天可以多次签到”与“同一时刻只允许一个进行中时段”是两个不同约束。`overlap` 用时间区间交集计算本日累计；不要把分页中的几个时段相加当成全日总数。

`CommunityProjection` 则展示 Redis 的另一种用途：把数据库事实转换成可重建的排序、关系、位图与近似访问计数。投影是查询加速，不取代内容权限。

### 第四步：后台任务

读 [Tasks](../backend/src/main/java/com/researchhub/aitask/Tasks.java) 的结构，再读 [TaskService](../backend/src/main/java/com/researchhub/aitask/TaskService.java)。先看 `submitWork → confirm`，再看 `claim → progress → finish`，最后研究取消、重试与维护。

| 概念 | 解决的问题 |
| --- | --- |
| SQL任务意图 | 进程中断后仍知道用户提交过什么 |
| 幂等键与请求摘要 | 重试不重复创建，同键不同内容被拒绝 |
| 额度流水 | 重试和恢复不能重复扣次数 |
| Outbox | 数据库提交成功而消息尚未发送时，仍可以补发 |
| Redis Stream | Worker领取后台工作，不占用用户HTTP请求一直等待 |
| 租约 | 执行者需要续期，失联后服务端可以回收槽位 |
| runVersion / leaseToken | 拒绝旧执行者的迟到回调 |
| 事件序号与SSE | 页面恢复进度并避免重复应用旧事件 |

这些机制各自保护不同边界，不是都叫“加锁”。细节分别在 `TaskRepository`、`TaskRuntime`、`TaskOutbox`、`TaskEvents`。

### 第五步：AI与GPU等编排功能

RAG从 `RagController → RagService → AiWorkGateway` 串到任务中心。Java负责用户、资料权限、任务和结果事实；Python负责解析、检索与模型计算。因此Java里没有模型推理实现是正常分工。

GPU从 `GpuController → GpuResources / GpuBookings / GpuTelemetry` 阅读。登记、连续预约和观测是三类操作。预约按完整区间提交，底层半小时粒度用于冲突计算；遥测表示当前观测，不直接承诺未来可用，也不负责结束实验室里的实际进程。

### 第六步：实验与报告（M7）

从 [ExperimentController](../backend/src/main/java/com/researchhub/research/ExperimentController.java) 进入 [ExperimentService](../backend/src/main/java/com/researchhub/research/ExperimentService.java)，重点看 `create`、`write`、`append`、`compareSnapshots`。主表维护最新修订号，历史表保存完整 JSON。理解事务中的行锁、客户端修订号和幂等键分别处理哪些并发问题。

再读 [ReportService](../backend/src/main/java/com/researchhub/research/ReportService.java) 的 `generate`，沿着 `TaskService.submitWork` 跟踪到任务意图、Worker 和 `AiWorkGateway.finish`。实验快照及证据权限由 Java 负责，Python 负责整理与生成。本人确认将当前正文版本与可导出状态关联。

完整使用方法、接口和阅读顺序见 [M7](M7.md)。

## 4. 前端如何配合后端

- `props`：父组件传入的数据和回调，例如已认证用户、要打开的资料ID。
- `useState`：页面自己的状态，例如输入草稿、加载状态和错误；更新会触发重新渲染。
- `useEffect`：和外部系统同步，例如发请求、订阅事件、注册定时器；注意依赖与清理函数。
- `useRef`：保存跨渲染需要的引用，但修改它不会自动重新渲染，例如光标位置和异步请求序号。
- `async/await`：等待网络或文件操作完成；等待期间用户可能切换页面，所以要防止旧请求覆盖新选择。
- `api.ts`：普通API请求入口；文件用FormData、一般表单用JSON，SSE由专门流工具处理。

建议先读 `auth/Login.tsx`，再读 `community/Community.tsx`。图片相关看 `CommunityImageEditor → imageEditing → MarkdownContent`；资料原文看 `Preview → MarkdownReader / PdfReader`；实时任务看 `TaskDetails → tasks/sse.ts`。

## 5. 如何确认自己读懂了

选一个小功能，写出“页面字段 → 请求地址 → Controller方法 → Service规则 → 数据表 → 返回字段”。然后尝试回答：未登录会怎样、别人传同一ID会怎样、重复提交会怎样、两个页面同时修改会怎样、请求失败后数据到底有没有保存？

阅读SQL迁移可以对照实体和查询理解表结构。已经执行的Flyway迁移文件有校验和，不要为了练习注释直接改旧迁移；需要新结构时应新增迁移。当前这次注释只涉及Java和前端源码，不修改迁移历史。
