# 实验室 NVIDIA GPU 真实采集与部署

ResearchHub 已具备模拟和真实观测两种模式。实验室服务器部署推荐启用真实模式，同一台服务器上的采集器使用本机 HTTP 上报，每 30 秒读取 `nvidia-smi` 一次。可自动识别 GPU 数量、稳定 UUID、编号、型号、显存、利用率、温度、功耗及风扇，无需 CUDA Python 包或 root 权限。驱动不提供的温度、功耗和风扇值显示为未知。真实设备的新预约时间由管理员发布。

Docker 部署请优先参考 [Docker Compose 部署手册](DOCKER_DEPLOYMENT.md)，使用宿主机网络的 Compose 配置时，本机 GPU 上报地址仍是 `127.0.0.1:18080`。修改真实模式配置后使用 `docker compose up -d --no-build backend` 重建后端，再在宿主机运行采集器。

本次在本机通过采集器夹具与真实 MySQL/Redis 的 GPU 集成测试，实际实验室机器的驱动、网络与部署服务仍需在服务器上按以下步骤验收。

## 1. 在实验室服务器验证驱动

进入已上传或检出的最新 ResearchHub 项目根目录，执行：

```bash
nvidia-smi
./scripts/gpu-agent.sh --probe
```

每张可见 NVIDIA GPU 应输出一行摘要。如果有五张卡，预期输出五行。`--probe` 只采集本机指标，不向服务端发送数据。采集器不会执行训练命令，也不采集进程命令行、文件路径或用户姓名。具体驱动支持字段可用 `nvidia-smi --help-query-gpu` 核对，参见 [NVIDIA 官方文档](https://docs.nvidia.com/deploy/nvidia-smi/)。

## 2. 配置真实模式

如果服务器尚未配置 `.env`，先复制 `.env.example` 为 `.env`，填写服务器自己的数据库地址、密码、模型等连接信息。已有环境不要覆盖。MySQL schema 为 `researchhub`，Redis DB 为 6，前缀为 `researchhub:`。如迁移已有数据库和文件，还需同步迁移 `.data` 与原有 `MODEL_MASTER_KEY`，否则已有模型和邮箱凭据无法解密。

编辑服务器项目根目录的 `.env`，设置：

```dotenv
GPU_REAL_ONLY=true
GPU_AUTO_REGISTER=true
GPU_REAL_SERVER_ID=lab-gpu-01
GPU_REAL_SERVER_NAME='实验室 GPU 服务器'
GPU_DEMO_ENABLED=false
```

执行一次以下命令生成或保留独立 `GPU_AGENT_TOKEN`（不显示凭据，`.env` 权限设为 600）：

```bash
./scripts/gpu-agent.sh setup
```

真实模式隐藏已登记的旧模拟设备，即使模拟卡存在于导入的数据库中，同时拒绝新模拟上报和预约。历史预约仍可在预约记录中查看和按原规则处理。有迁移中的模拟预约时，在切换前通过管理员页面结束或取消不再需要的有效预约，避免历史预约占用同一用户的时间。关闭已运行的 `gpu-mock.sh` 模拟进程。

`GPU_AUTO_REGISTER=true` 允许使用真实采集专用凭据、且标识与 `GPU_REAL_SERVER_ID` 一致的签名批次自动登记该服务器和新见到的显卡。后续批次按 UUID 更新观测及历史，不重复登记，也不会自动发布预约时段或重新启用管理员停用的设备。已有设备的编号、型号、显存总量与真实上报不一致时拒绝批次，避免错误绑定已有预约。设备清单固定后可将自动登记改回 false 并重启后端，后续已登记卡继续上报。默认开发模式仍可运行模拟器。

## 3. 启动 ResearchHub 及采集器

完整平台需要 Java 17、Python 3.11+、Node 22、MySQL、Redis。先准备依赖和构建产物，首次部署才需要安装依赖。现有服务器环境或数据库无需替换。

```bash
./scripts/ai.sh setup
./scripts/backend.sh package -DskipTests
./scripts/frontend.sh ci
./scripts/frontend.sh run build
```

在项目根目录分别启动以下 tmux 会话（已有相同服务正在运行时，先停止旧实例再启动新版）：

```bash
tmux new -d -s rh-backend 'set -a; source .env; set +a; cd backend; exec java -jar target/researchhub-backend-0.1.0.jar'
# 后端启动后确认健康检查；初次账号可按 README 的管理员初始化命令创建。
curl http://127.0.0.1:18080/actuator/health
tmux new -d -s rh-ai './scripts/ai.sh run'
tmux new -d -s rh-worker './scripts/worker.sh run'
```

Java 默认监听 `127.0.0.1:18080`，AI 默认监听本机 18100。前端正式部署使用构建后的 `frontend/dist`，由同一 HTTPS 站点（例如 Nginx）提供静态资源和 API 反向代理。站点应将 `/api/` 转发到 `http://127.0.0.1:18080`，保留 WebSocket Upgrade 支持（消息中心）及关闭代理缓冲（AI SSE），SPA 使用 `try_files $uri $uri/ /index.html`。后端 `.env` 的 `ALLOWED_ORIGINS` 设为实际浏览器访问的站点 origin（例如 `https://researchhub.example.org`），HTTPS 使用 `COOKIE_SECURE=true`。开发核验可另开 `./scripts/frontend.sh run dev`，它监听本机 5174。数据库、Worker、AI 和 GPU 内部接口无需对外开放。远程站点的域名、证书、Nginx 服务账号文件读取权限由部署环境配置。

应用启动后先验证一次真实采集：

```bash
./scripts/gpu-agent.sh --once
```

成功时输出时间和「已上报 N 张 GPU」。同机部署默认使用 `http://127.0.0.1:${SERVER_PORT}`（默认 18080），服务器标识默认取 `GPU_REAL_SERVER_ID`，不需要另写采集配置。随后启动常驻采集：

```bash
tmux new -d -s rh-gpu './scripts/gpu-agent.sh --interval 30'
tmux attach -t rh-gpu
```

按 `Ctrl+B` 再按 `D` 即可离开会话并继续后台运行。采集器遇到临时故障会在下一轮重试；服务器重启后需要重新启动 tmux 会话。查看会话使用 `tmux ls`，查看最近日志可运行 `tmux capture-pane -p -t rh-gpu -S -30`。需要停止采集时，在该会话中按 `Ctrl+C`。停止超过 90 秒后界面将显示过期/未知。

管理员登录网页，打开「算力中心 → GPU 状态」，应只看到真实卡，采样时间持续更新，功耗和风扇在驱动支持时显示。进入「GPU 管理 → 发布开放时间」设置实际预约时段。

## 4. 如果应用和 GPU 不在同一台服务器

采集端仅需 `infra/gpu_agent.py` 和 Python 3。部署站点仅在需要跨机上报时开放精确路径 `/internal/gpu/telemetry` 的 HTTPS POST，使用有效证书。其余 `/internal/` 保持内部访问。校园服务器通过出站 HTTPS 主动上报。

通过 SSH 将脚本复制到 GPU 服务器。在该服务器建立权限 600 的 `~/.researchhub-gpu-agent.env`，内容如下：

```dotenv
RESEARCHHUB_URL=https://你的ResearchHub部署域名
GPU_AGENT_TOKEN=从部署端安全配置中复制的真实采集凭据
GPU_SERVER_ID=lab-gpu-01
```

在 GPU 服务器执行：

```bash
chmod 600 ~/.researchhub-gpu-agent.env
set -a; source ~/.researchhub-gpu-agent.env; set +a
python3 ~/researchhub-gpu-agent.py --once
# 确认成功后，在同一服务器开启 tmux 常驻会话
# 此命令在新 shell 内重新加载采集配置
tmux new -d -s rh-gpu 'set -a; source ~/.researchhub-gpu-agent.env; set +a; exec python3 -u ~/researchhub-gpu-agent.py --interval 30'
```

上报请求使用时间戳、随机数与 HMAC-SHA256 签名，凭据需与模拟器不同。确保两个机器的系统时间准确。不要把凭据写入 Git 或命令行参数。

## 5. 排查

| 表现 | 检查 |
| --- | --- |
| `FileNotFoundError` 或 `CalledProcessError` | `nvidia-smi` 是否在 PATH 中，NVIDIA 驱动及当前用户是否能读取设备 |
| HTTP 401 / `GPU_AGENT_UNAUTHORIZED` | 真实 token 是否一致，服务器时钟差是否在 120 秒内 |
| HTTP 403 / `GPU_SERVER_UNREGISTERED` 或 `GPU_DEVICE_UNREGISTERED` | 后端是否启用 `GPU_AUTO_REGISTER=true` 并已重启，或在管理员页面手动登记对应设备 |
| `GPU_SOURCE_MISMATCH` | `GPU_SERVER_ID` 和后端 `GPU_REAL_SERVER_ID` 是否一致，设备来源是否为 REAL |
| `GPU_DEVICE_MISMATCH` | 对比 `--probe` 输出与登记的 UUID、编号、型号、显存总量，核对硬件变化后再处理旧设备 |
| `ConnectionRefusedError` / `URLError` / HTTP 502 | 后端是否启动，采集地址、端口或 HTTPS 反代是否正确 |
| 页面还显示五张模拟卡 | 部署端是否设置了 `GPU_REAL_ONLY=true`，是否重新启动新版后端，并刷新页面 |
| 只有历史数据 / 未知 | `tmux capture-pane` 查看采集器是否还在上报，是否超过 90 秒未收到新数据 |
