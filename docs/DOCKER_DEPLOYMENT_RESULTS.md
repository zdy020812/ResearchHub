# Docker 部署适配验收（2026-12-23）

正式部署入口为根目录 `compose.yaml`，使用 Linux 宿主机网络，由同一项目运行前端、后端、AI、Worker，按需开启 HTTPS 与 TURN。部署者继续使用现有 MySQL `researchhub` 和 Redis DB 6，不创建数据库容器。业务文件、向量库及模型缓存使用七个宿主机绑定目录。

## 本机实际验证

| 验证 | 结果 |
| --- | --- |
| Java 全量测试 `./scripts/backend.sh test` | 最新代码 174 项通过，0 失败、0 错误、0 跳过；覆盖认证、文档、模型与邮件、GPU、任务、社区、签到，以及会议简繁转换 |
| Python 全量测试 `./scripts/ai.sh test` | 31 项通过 |
| `./scripts/frontend.sh run build` | TypeScript 与生产 Vite 构建通过；仍有既有 chunk 体积提示 |
| `./scripts/frontend.sh run test:sse` | 6 项通过 |
| Chrome 隔离即时通信验收 `ai-service/.venv/bin/python tests/im_acceptance.py` | 实时收发、已读/重连、图文、权限、私聊/群聊、提及/撤回/转发、双人及三人真实 WebRTC RTP、视频与屏幕共享流程通过；使用本机合成媒体与临时账号 |
| CPU 会议转写 | 使用本机合成中文语音与既有 Whisper base 缓存，实际返回转写片段；没有额外向外部模型提交会议内容 |
| Compose 官方 CLI v5.8.1 | 独立临时目录和合成 `.env` 验证默认四服务、开启 TLS/TURN 后六服务，全部解析通过；宿主机网络、数据挂载、环境变量、服务依赖和健康检查均从实际 Compose 输出核对 |
| 镜像标签 | Docker Registry 清单确认 Maven、Temurin、Node、Python、Nginx、coturn 所用标签提供 Linux amd64 镜像 |
| Linux Python 3.13 x86_64 依赖解析 | 使用 uv 针对 manylinux 2.28 x86_64 和只使用 wheel 模式解析成功，共 157 个包；CPU PyTorch 2.15.0+cpu、torchvision 0.29.2+cpu，语音、解析、ONNX、向量依赖均可解析 |
| Nginx HTTP/TLS 转发 | `python3 tests/deploy_proxy_test.py` 通过，两层真实本机 Nginx、合成 HTTP 后端，验证 HTTPS、SPA fallback、API 路径、转发 IP/协议、Upgrade 头和内部接口 404 |
| 宿主机服务联通测试 | 使用隔离 Java 后端、真实 DB 6、Python AI 和 Worker，Java readiness UP、代理真实 IP 限流、AI 授权健康及匿名拒绝、Worker 心跳、实际签名 GPU HTTP 上报均通过；只使用合成采样 |
| Redis 项目备份工具 | 随机测试子前缀内实际导出/恢复二进制值、TTL、Stream 及消费组；拒绝覆盖已有命名空间，其他测试前缀数据未受影响 |
| 部署准备脚本 | 临时合成 `.env` 重复执行两次，确认 UID/GID 配置幂等、七个目录创建、原凭据不变 |
| GPU 脚本回归 | 真实数据字段解析、签名及默认本地上报配置的 Python 测试与模拟器测试通过；未连接实验室真实 GPU |

当前 macOS 没有 Docker Engine，因此没有在本机运行 Linux Docker 容器，也没有将 Compose 配置解析等同于镜像构建或容器运行成功。Linux wheel 解析验证了依赖可用性，完整镜像实际安装与运行仍须在目标 Linux 服务器验收。

## 部署完成的验收条件

按 [Docker 部署手册](DOCKER_DEPLOYMENT.md) 完成服务器构建及 `./scripts/deploy-check.sh`，实际检查现有账号、文档和其他历史数据、RAG 及引用、消息/音视频、会议纪要、真实 GPU 上报，以及服务重启后的数据持久性。HTTPS 证书、SMTP、外部模型、校内网络和 TURN 的真实可达性依赖实验室环境。跨网络视频和 GPU 实际采样未在本机冒充真实服务器结果。

本次测试复用既有 MySQL/Redis，使用独立随机测试前缀及临时账号、隔离文件目录。既有数据库服务、生产项目前缀、实际 `.env` 主密钥及本地业务数据未重置。没有进行真实数据库迁移或正式服务器部署。
