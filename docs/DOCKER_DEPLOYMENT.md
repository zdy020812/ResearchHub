# ResearchHub Linux Docker Compose 部署手册

这份手册面向第一次将完整前后端项目部署到实验室服务器的同学。按照下列步骤操作，可以亲自完成源码同步、数据库与文件迁移、构建镜像、启动容器、访问验证、HTTPS、GPU 数据采集以及后续更新。

项目正式部署入口是根目录 `compose.yaml`。它复用已有 MySQL 与 Redis，不会启动、替换或清空两个数据库。之前 `infra/compose.full.yaml` 是早期独立演示环境，不适用于保留已有数据的此次部署。

**首次部署阅读顺序**：先完成第 1～7 节，在独立 SSH 隧道中访问已部署服务并验证 GPU；然后配置第 8～9 节，让实验室成员通过 HTTPS 使用音视频等功能。第 11 节是逐项验收清单，第 12～14 节供日常维护和故障排查。

## 0. 先理解部署结构

```mermaid
flowchart TD
  U[浏览器] -->|HTTPS 或本机 SSH 隧道| E[可选 TLS 入口 Nginx]
  E --> F[前端容器 Nginx · 127.0.0.1:15174]
  F -->|API / SSE / WebSocket| B[Java 后端 · 127.0.0.1:18080]
  B --> M[现有 MySQL · researchhub]
  B --> R[现有 Redis · DB 6]
  B --> A[AI 服务 · 127.0.0.1:18100]
  W[Python Worker] --> R
  W --> B
  W --> A
  A --> V[本地持久 Qdrant 与模型缓存]
  G[宿主机 GPU 采集器 · tmux] -->|签名 POST| B
  H[真实 NVIDIA GPU] --> G
```

- 默认有 `backend`、`ai`、`worker`、`frontend` 四个容器。AI 与 Worker 共用同一个 Python CPU 镜像，进程职责不同。Qdrant 默认是存放磁盘的本地模式，由 AI 服务独占访问。
- `tls` profile 为可选 HTTPS 入口，`media` profile 为可选 TURN 音视频中继。已有 HTTPS 或 TURN 服务时，可以直接复用。
- 采用 Linux `network_mode: host`。现有 MySQL / Redis 若监听 `127.0.0.1`，容器可直接访问，不需要修改两个数据库的监听方式。前端内部端口、Java 与 AI 内部端口也绑定回环地址。此方式针对真实 Linux 服务器，Docker Desktop 的虚拟机网络行为不同。参见 [Docker Compose 网络](https://docs.docker.com/compose/how-tos/networking/)。
- GPU 采集器直接在服务器宿主机运行 `nvidia-smi`，每 30 秒签名上报。AI 文档解析、Embedding 和会议转写使用 CPU，不抢占实验室 GPU。无需为业务容器配置 NVIDIA Container Toolkit。

| 组件 | 默认地址 / 端口 | 谁访问 |
| --- | --- | --- |
| 入口 HTTPS | 443（可选） | 实验室授权网络中的浏览器 |
| 前端 Nginx | 127.0.0.1:15174 | HTTPS 反代、SSH 隧道 |
| Java | 127.0.0.1:18080 | 前端 Nginx、AI、Worker、GPU 采集器 |
| FastAPI | 127.0.0.1:18100 | Java、Worker |
| MySQL | 现有地址，通常 127.0.0.1:3306 | Java |
| Redis | 现有地址，通常 127.0.0.1:6379，固定 DB 6 | Java、Worker |
| TURN | 可选 3478 TCP/UDP、49160–49200 UDP | 浏览器 WebRTC 客户端 |

后端、AI、数据库和采集接口保持内部访问。所有业务浏览器 API 使用同源 `/api`；前端代理支持 WebSocket、SSE、上传以及刷新 SPA 路由。

## 1. 连接并检查服务器

以下服务器命令以常见 Linux（Ubuntu/Debian、x86_64）为例。在自己的电脑终端 SSH 到实验室服务器，地址和用户名换成实际值：

```bash
ssh 用户名@实验室服务器地址
```

检查宿主机：

```bash
uname -m
cat /etc/os-release
whoami
id
free -h
df -h .
nvidia-smi
python3 --version
tmux -V
docker version
docker compose version
```

建议预留数十 GB 磁盘空间供镜像、模型及数据，AI 内存和 CPU 需求随着 PDF 长度、模型缓存和并发变化。当前项目使用 Java 17、Node 22、Python 3.13 构建镜像，这些运行时由镜像提供。宿主机只需要 Docker Engine、Compose、用于采集及迁移的 Python 3、tmux，以及相应数据库客户端。

如果服务器已有 Docker，不要重新安装。缺失时请按服务器系统执行 [Docker Engine Ubuntu 官方安装步骤](https://docs.docker.com/engine/install/ubuntu/) 或对应发行版说明。Docker Compose 插件参见 [安装说明](https://docs.docker.com/compose/install/linux/)。实验室服务器上的安装和开放端口依照实验室管理员授权执行。Docker 用户组权限等同主机高权限的一部分，通常使用实验室提供的 Docker 账号或 `sudo docker`。

检查已运行的服务和端口：

```bash
ss -lntup | head -50
docker ps
# 若已有宿主机数据库，检查其服务和端口即可，不需要重启。
mysql --version
redis-cli --version
```

若 15174、18080 或 18100 已由其他应用占用，选择空闲端口并修改配置，避免终止其他同学的进程。

## 2. 上传当前源码和配置

回到个人电脑。以下以 Bash / Zsh 为例，替换服务器地址和用户名。确保 SSH 可以连接。

```bash
cd '/Users/deyong/Desktop/简历项目/ResearchHub'
LAB_USER=你的服务器用户名
LAB_HOST=你的服务器地址
ssh "$LAB_USER@$LAB_HOST" 'mkdir -p ~/ResearchHub && chmod 700 ~/ResearchHub'
```

若你已经把当前所有源代码提交并推送到自己的仓库，可以在服务器 `git clone`。如果本地尚有未提交的代码（包括新 Docker 配置、功能与数据库迁移），应同步当前工作目录，避免漏掉最新功能。推荐：

```bash
rsync -av \
  --exclude='.git/' --exclude='.env' --exclude='.env.*' --exclude='.data/' \
  --exclude='.run/' --exclude='.tls/' --exclude='.turn/' --exclude='.backups/' \
  --exclude='node_modules/' --exclude='target/' --exclude='dist/' \
  --exclude='.venv/' --exclude='__pycache__/' --exclude='*.tsbuildinfo' \
  --exclude='frontend/public/pdfjs/' --exclude='infra/captured-mail/' \
  --exclude='ResearchHub_需求与技术方案_Codex执行版_V2.1.md' \
  ./ "$LAB_USER@$LAB_HOST:~/ResearchHub/"
# .env.example 是模板，单独同步。
scp .env.example "$LAB_USER@$LAB_HOST:~/ResearchHub/.env.example"
```

正式运行必须有 `.env`。如果沿用现有数据库、配置密钥或迁移现有数据，应将原 `.env` 安全复制到部署机器。服务器已存在 `.env` 时先备份、合并所需值，不要直接覆盖已配置的连接与密钥。新部署目录可执行：

```bash
# 检查目标 .env 是否已存在；未存在时才执行 scp。
ssh "$LAB_USER@$LAB_HOST" 'test ! -e ~/ResearchHub/.env' && \
  scp .env "$LAB_USER@$LAB_HOST:~/ResearchHub/.env" && \
  ssh "$LAB_USER@$LAB_HOST" 'chmod 600 ~/ResearchHub/.env'
```

若是全新系统、不会使用任何既有模型/邮箱配置，则可在服务器复制 `.env.example` 为 `.env`，填写新连接信息。已有数据迁移时必须保留原 `MODEL_MASTER_KEY`，它决定数据库中模型 API Key、邮件授权码能否解密。原 `REDIS_PREFIX`、用户数据和文件路径也有对应关系。不要提交真实 `.env`、证书私钥或数据库备份到 Git。

## 3. 保留或迁移 MySQL、Redis 与文件

根据实际数据库所在位置，只选择下面对应的方式。

### 方式 A：服务器已经有你要使用的数据库，或能通过已授权网络直接连接原数据库

保持原有数据库和 Redis 进程。检查连接，MySQL 应包含 `researchhub`，Redis 使用 DB 6：

```bash
mysql -h 127.0.0.1 -P 3306 -u 你的MySQL账号 -p -e 'SHOW DATABASES;'
mysql -h 127.0.0.1 -P 3306 -u 你的MySQL账号 -p researchhub \
  -e 'SELECT version,description,success FROM flyway_schema_history ORDER BY installed_rank;'
redis-cli -h 127.0.0.1 -p 6379 --askpass -n 6 PING
redis-cli -h 127.0.0.1 -p 6379 --askpass -n 6 INFO server
```

MySQL 与 Redis 如在其他机器，把地址替换为实际的私有网络地址。Redis 无密码时省略 `--askpass`。项目启动会自动校验已有 Flyway 迁移并增量更新数据库。部署前建议先在现有数据库上执行下方备份命令保存恢复点，因为迁移可能改变结构。保持现有 `.env` 连接信息与 `.data` 原文件一致。直接复用的数据库无需导入备份。

### 方式 B：当前数据在个人电脑，要搬到实验室服务器

这是一次数据迁移。源数据库和原始数据保留，目标数据库必须是新的空 `researchhub`，不能将 SQL 导入一个已有业务表的库。目标服务器上如果已经安装 MySQL 和 Redis，可以使用现有进程中的空项目库/DB 6 命名空间。其他数据库与其他 Redis Key 不受影响。

先在原电脑完成正在运行的 AI 任务、GPU/社区操作和会议记录，停止 ResearchHub 自己的后端、AI、Worker 与模拟器，避免备份时持续修改业务数据。数据库进程保留在线。确认没有其他 ResearchHub 实例继续写入同一个数据库及前缀。

#### B1. 导出 MySQL

原电脑终端，在项目根目录创建私有备份目录：

```bash
umask 077
mkdir -p .backups/migration
# 用户名以当前 .env 为准，-p 会提示输入密码。
mysqldump -h 127.0.0.1 -P 3306 -u 你的MySQL账号 -p \
  --single-transaction --skip-add-drop-table --no-tablespaces \
  --set-gtid-purged=OFF --routines --triggers --events \
  researchhub > .backups/migration/researchhub.sql
```

macOS 如命令不在 PATH 内，可用 `/usr/local/mysql/bin/mysqldump`。SQL 备份包含用户、文档元数据、AI 会话与任务、配置密文、预约、社区、实验、消息和会议数据。检查命令退出码为 0 且备份文件非空，不要在聊天中粘贴 SQL 内容。

#### B2. 导出 Redis 项目状态

Redis DB 6 可能还有其他应用的数据，因此提供按 `REDIS_PREFIX` 导出本项目 Key 的工具，不使用整个 Redis RDB 替换目标 Redis。它通过 `DUMP`/`RESTORE` 保留二进制值、Stream 消费组和剩余有效期。导出期间仍应暂停业务写入，已经到期的验证码/会话不会被复活。参见 [Redis DUMP](https://redis.io/docs/latest/commands/dump/) 与 [RESTORE](https://redis.io/docs/latest/commands/restore/)。

原电脑直接复用当前 AI 虚拟环境：

```bash
ai-service/.venv/bin/python scripts/redis-project-backup.py export \
  .backups/migration/redis-keys.jsonl
ai-service/.venv/bin/python scripts/redis-project-backup.py inspect \
  .backups/migration/redis-keys.jsonl
```

该脚本读取项目 `.env`，只操作 DB 6 指定的项目命名空间。导出不会修改源 Redis。迁移目标 Redis 推荐使用与源兼容的相同或更新版本，先查看 `INFO server`，因为较旧 Redis 可能无法识别新版本序列化数据。所有 Redis 备份都包含敏感业务状态，注意保管。

#### B3. 同步业务文件、向量库和备份

默认 `.data` 目录与数据库相互依赖，单独拷贝数据库并不能恢复 PDF、Markdown、图片或向量。

| 目录 | 保存内容 |
| --- | --- |
| `.data/documents` | PDF / Markdown 原件 |
| `.data/avatars` | 头像 |
| `.data/community` | 社区图片 |
| `.data/im` | 聊天和群组图片及相关文件 |
| `.data/qdrant` | 本地持久向量数据 |
| `.data/models` | 本地 Embedding / Docling / Whisper 权重缓存 |
| `.data/parsed` | PDF 解析缓存 |

停止原 AI 进程之后再复制 Qdrant，避免文件写入和锁冲突。当前部署默认所有目录都挂载到容器中。如果源 `.env` 已配置自定义储存路径，先检查对应目录并同步实际内容。新服务器若已有 `.data`，先备份旧目录和明确是否为同一份数据，不直接覆盖正在运行的应用数据。

```bash
# 在个人电脑，仍处于项目根目录。
ssh "$LAB_USER@$LAB_HOST" 'umask 077; mkdir -p ~/ResearchHub/.data ~/ResearchHub/.backups/migration'
rsync -av .data/ "$LAB_USER@$LAB_HOST:~/ResearchHub/.data/"
scp .backups/migration/researchhub.sql .backups/migration/redis-keys.jsonl \
  "$LAB_USER@$LAB_HOST:~/ResearchHub/.backups/migration/"
```

同时安全复制原 `.env`（保持 `MODEL_MASTER_KEY`），之后只将数据库连接改成目标服务器实际的连接信息。在服务器上把目录及备份权限检查为部署用户可读写。若模型缓存有跨机器的符号链接或引用个人电脑路径，模型可重新下载；原件和向量文件需要与 SQL 保持一致。

#### B4. 导入到空项目库

在服务器上用已有 MySQL 具备相应权限的账号检查目标状态。只有当 `researchhub` 不存在或确认为空时执行：

```bash
mysql -h 127.0.0.1 -P 3306 -u 你的MySQL账号 -p \
  -e 'CREATE DATABASE IF NOT EXISTS researchhub DEFAULT CHARACTER SET utf8mb4;'
mysql -h 127.0.0.1 -P 3306 -u 你的MySQL账号 -p \
  -e "SELECT COUNT(*) AS tables_in_researchhub FROM information_schema.tables WHERE table_schema='researchhub';"
# 上一步必须输出 0，才执行下方导入。
mysql -h 127.0.0.1 -P 3306 -u 你的MySQL账号 -p researchhub \
  < .backups/migration/researchhub.sql
```

如果目标已有数据，应停止导入、改为方式 A 或单独决定迁移计划。勿执行 `DROP DATABASE`。若服务器要求应用专用账户，由 MySQL 管理员创建对 `researchhub.*` 有所需 DDL/DML 权限的账户，供 Flyway 迁移和日常访问；不要给应用其他数据库的权限。

#### B5. 导入 Redis 项目 Key

服务器可创建独立轻量 Python 环境，只安装 Redis 客户端，不需安装整个 AI 依赖：

```bash
python3 -m venv .run/redis-migration-venv
.run/redis-migration-venv/bin/python -m pip install redis==8.2.0
# 此前 .env 应已经填写目标 Redis 地址、密码，前缀与原备份一致。
.run/redis-migration-venv/bin/python scripts/redis-project-backup.py inspect \
  .backups/migration/redis-keys.jsonl
.run/redis-migration-venv/bin/python scripts/redis-project-backup.py restore \
  .backups/migration/redis-keys.jsonl
```

恢复命令显式要求目标前缀尚未存在任何 Key，发现已有数据时退出，不使用 `REPLACE`、`FLUSHDB` 或 `FLUSHALL`。恢复失败可能留下部分本次导入的 Key；先查清版本兼容与错误，再由管理员确定如何处理本次部分恢复，不能清空整个 DB 6。若目标 Redis 已是原有服务，直接复用即可。

MySQL、Redis 和文件迁移完成后，原服务器不要再继续以同一份业务数据提供写服务，避免出现两套独立状态。

## 4. 配置 Docker 部署环境

回到实验室服务器项目目录：

```bash
cd ~/ResearchHub
nano .env
```

检查已有连接信息。以下只展示必要配置的结构，密码替换成实际值。不要把示例占位符当作密码：

```dotenv
MYSQL_HOST=127.0.0.1
MYSQL_PORT=3306
MYSQL_DATABASE=researchhub
MYSQL_USERNAME=实际已有的MySQL账号
MYSQL_PASSWORD='实际密码'
REDIS_HOST=127.0.0.1
REDIS_PORT=6379
REDIS_DATABASE=6
REDIS_PASSWORD='实际密码'
REDIS_PREFIX=researchhub:
SERVER_PORT=18080
AI_SERVICE_PORT=18100
# 保留原有 AI_WORKER_TOKEN 与 MODEL_MASTER_KEY 值。
# 首轮通过 SSH 隧道体验 HTTP，之后在第 8 节切换 HTTPS。
RH_DATA_DIR=./.data
RH_IMAGE_TAG=v1
RH_WEB_PORT=15174
RH_ALLOWED_ORIGINS=http://127.0.0.1:15174,http://localhost:15174
RH_COOKIE_SECURE=false
# GPU 真实模式
GPU_REAL_ONLY=true
GPU_AUTO_REGISTER=true
GPU_DEMO_ENABLED=false
GPU_REAL_SERVER_ID=lab-gpu-01
GPU_REAL_SERVER_NAME='实验室 GPU 服务器'
```

`MODEL_MASTER_KEY` 与 `AI_WORKER_TOKEN` 需要保留既有值。仅限明确全新、没有历史加密凭据的数据库，才可以用 `openssl rand -base64 32` 生成主密钥并自行写入 .env，并运行 `python3 ai-service/config.py` 生成 Worker token。不要重新生成已迁移数据库的加密主密钥。

以下两条命令分别生成或保留真实 GPU 专用凭据、准备持久目录和部署 UID/GID：

```bash
./scripts/gpu-agent.sh setup
./scripts/deploy-prepare.sh
```

第二条命令必须由拥有部署目录的普通用户运行，脚本只准备数据目录和 `RH_UID`、`RH_GID` 配置并核验必需密钥。容器用同一个 UID/GID 写入绑定目录，无需将全部文件改为公共权限或让 Java/Python 以 root 身份运行。若之前用 root 拷贝造成无法读写，核实文件所属用户，针对本项目数据目录修复后再运行。它不会连接或修改数据库。

注意 `RH_DATA_DIR` 应为 Linux 宿主机绝对路径或项目相对路径，例如 `./.data`。Compose 将内部储存路径固定映射到容器内目录，旧开发环境的 `DOCUMENT_STORAGE_ROOT`、`QDRANT_PATH` 等本机路径会由 Compose 覆盖。如果配置了 `MEETING_ASR_MODEL` 本地模型目录，请填写容器里的路径（例如 `/app/.data/models/meeting-whisper-base`）或有效模型 ID。空值会优先使用该默认缓存目录，其次下载公开 Whisper base 权重。若使用已有远端 Qdrant，保留 `QDRANT_URL`/`QDRANT_API_KEY`。

## 5. 构建镜像并首次启动

在服务器项目根目录执行：

```bash
docker compose config --quiet
docker compose config --services
# 可在 tmux 里完成第一次耗时的镜像构建。
docker compose build
```

`config --quiet` 仅验证配置，避免 `docker compose config` 将真实环境变量打印到终端。镜像包括：

- `researchhub/backend:v1`，Maven 多阶段构建 JAR，Java 17 运行。
- `researchhub/frontend:v1`，Node 22 构建静态资源，Nginx 提供页面。
- `researchhub/ai:v1`，Python 3.13，含 Docling、FastEmbed、Qdrant、PyMuPDF、Whisper/PyAV，安装 CPU 版 PyTorch，AI/Worker 共用。

首次构建需要服务器可访问 Maven、npm、PyPI 和 PyTorch CPU 包官方索引。构建时间依赖网络，后续依赖层可缓存。模型权重独立持久化，不打入业务镜像。可通过配置公司/实验室批准的镜像加速服务改善下载。

启动容器：

```bash
docker compose up -d --no-build
docker compose ps
docker compose logs -f --tail=100 backend
```

`Ctrl+C` 只退出日志查看，不停止已后台运行的容器。后端连接现有 MySQL/Redis，Flyway 自动应用缺少的迁移。AI 等待后端数据库就绪后启动，Worker 等待 AI 健康后启动，前端等待后端就绪后启动。

逐个验证：

```bash
curl -fsS http://127.0.0.1:18080/actuator/health/readiness
./scripts/deploy-check.sh
```

后端 readiness 检查应用、MySQL、Redis；完整 `/actuator/health` 还包含启用邮箱的连接检查，SMTP 故障会导致完整健康检查下降，但不会阻塞正常的平台启动和密码登录。`deploy-check.sh` 校验容器状态、后端 DB/Redis、AI 授权健康、Worker 当前心跳和前端 API 代理。若使用自定义端口，脚本从容器环境读取对应端口。使用 `sudo docker` 的环境可在受信的管理终端分别执行其 `docker compose exec ...` 命令。

如果已有管理员账户，在迁移后可直接登录。仅全新数据库需要首次初始化管理员。使用一次性容器执行 CLI，不启动第二个长期后端。注意：对已有管理员显式传入密码会更新密码并撤销原会话，所以仅在新建/有意重设时提供 `ADMIN_INIT_PASSWORD`：

```bash
# Bash 终端中输入密码，避免写进命令历史。
read -rs -p '管理员密码: ' ADMIN_INIT_PASSWORD; echo
export ADMIN_INIT_PASSWORD
docker compose run --rm --no-deps -e ADMIN_INIT_PASSWORD backend --init-admin=你的管理员邮箱
unset ADMIN_INIT_PASSWORD
```

此 CLI 与正式服务使用相同数据库和持久目录，同时保留原来只允许管理员显式初始化的规则。已有普通用户不能通过该命令升级角色。

## 6. 在个人电脑访问部署后的系统（先通过 SSH 隧道）

首次验收使用 SSH 端口转发，容器和数据库仍在服务器运行。个人电脑另开终端：

```bash
ssh -N -L 15174:127.0.0.1:15174 你的用户名@实验室服务器地址
```

保持这个 SSH 终端打开，在浏览器访问 `http://127.0.0.1:15174`。如果个人电脑的 15174 已占用，则将第一个 15174 换成其他端口，例如 15175，同时服务器 `.env` 的 `RH_ALLOWED_ORIGINS` 改成实际浏览器 origin，再重建后端容器。浏览器访问的地址才是 Origin，不能写容器内部地址。

此处只用于个人调试。浏览器通常将 localhost 视为可信上下文，所以可以先体验摄像头、麦克风和定位。正式供实验室成员从其他设备访问时，请按第 8 节配置真正的 HTTPS。

## 7. 把 GPU 模拟数据替换成真实数据

同一台服务器部署时，业务容器和采集器共享回环网络。GPU 采集脚本在宿主机运行，不需要进入容器。

先核对真实硬件：

```bash
cd ~/ResearchHub
nvidia-smi
./scripts/gpu-agent.sh --probe
```

确认第 4 节设置了 `GPU_REAL_ONLY=true`、`GPU_AUTO_REGISTER=true`、`GPU_DEMO_ENABLED=false`。配置修改后需重新创建后端容器：

```bash
docker compose up -d --no-build backend
# 等 backend 健康后验证
./scripts/gpu-agent.sh --once
```

后端读入同一 `.env` 的 `GPU_AGENT_TOKEN` 和 `GPU_REAL_SERVER_ID`，首次合法签名批次自动建真实设备记录。原有模拟设备及历史预约保留在数据库中，真实模式下隐藏模拟设备且拒绝新模拟预约。若从旧数据库迁移时有仍有效的演示预约，请事先通过管理页面按实际情况取消或结束。

如果 `--once` 成功，启动常驻采集：

```bash
tmux new -d -s rh-gpu './scripts/gpu-agent.sh --interval 30'
tmux capture-pane -p -t rh-gpu -S -20
tmux attach -t rh-gpu
```

按 `Ctrl+B` 再按 `D` 离开会话。`tmux ls` 查看会话，`tmux attach -t rh-gpu` 进入查看，`Ctrl+C` 停止采集。服务器重启后需重新启动采集会话；业务 Docker 容器则配置了 `restart: unless-stopped`。

在网页打开「算力中心」，核对真实 GPU 张数、型号、显存和最近上报时间。驱动不支持的功耗/风扇等指标显示未知；停采超过 90 秒后显示过期。管理员进入 GPU 管理，为真实设备发布开放预约时间。平台通过观测和预约登记协助算力分配，GPU 实际训练仍依照实验室规则进行。

如果采集服务器与部署服务器不同，请按 [GPU 采集指南](GPU_AGENT_SETUP.md) 的跨机 HTTPS 签名上报方式配置。默认 Compose 前端故意拦截 `/internal/`；跨机时由部署管理员仅开放 `/internal/gpu/telemetry` 的精确 HTTPS POST 路径，独立配置采集端的 `RESEARCHHUB_URL`，其他内部接口不开放。

## 8. 正式 HTTPS 入口

实验室成员使用 `https://你的站点地址` 登录，需要实验室可访问的域名或 IP，以及对成员浏览器可信的证书。摄像头、音频、屏幕共享、定位、剪贴板等浏览器能力依赖可信安全上下文，正式环境应使用 HTTPS。参见 [MDN 安全上下文](https://developer.mozilla.org/en-US/docs/Web/Security/Defenses/Secure_Contexts/features_restricted_to_secure_contexts)。

### 方式 A：复用已有 HTTPS 反代（优先）

若实验室已有 Nginx、Caddy、校内 Web 网关及已签发证书，由管理员配置该域名到本机 `http://127.0.0.1:15174`。外层 Nginx 需保留 Upgrade/Connection、Host 与真实客户端地址，禁用 SSE 缓冲。参考 `infra/nginx/https.conf.template`，该模板内的证书路径和 `${RH_*}` 变量应换成实际值。外部入口应覆盖客户端传来的 `X-Forwarded-For` 为 `$remote_addr` 与 `X-Forwarded-Proto` 为 `https`。任何 `/internal/` 和 `/actuator/` 路径均保持拒绝访问。

### 方式 B：启用 Compose 的 HTTPS profile

已经拿到实验室或可信 CA 签发的证书时，可直接使用随项目提供的第二层 Nginx 容器。示例域名 `researchhub.example.org` 换成实际域名。确保证书的 SAN 包含实际浏览器访问地址，客户端信任签发 CA；有开放互联网的合法域名可使用 Let's Encrypt 等证书服务。校内不能公网验证的域名应使用实验室批准的证书或 CA。

```bash
cd ~/ResearchHub
umask 077
mkdir -p .tls
# 将自己取得的证书与私钥复制到下列文件（路径按实际证书来源修改）。
cp /实际证书路径/fullchain.pem .tls/fullchain.pem
cp /实际私钥路径/privkey.pem .tls/privkey.pem
chmod 600 .tls/privkey.pem
```

修改 `.env`：

```dotenv
RH_ALLOWED_ORIGINS=https://researchhub.example.org
RH_COOKIE_SECURE=true
RH_HTTPS_BIND=0.0.0.0
RH_HTTPS_PORT=443
RH_TLS_DIR=./.tls
```

如希望绑定某一张实验室网卡，`RH_HTTPS_BIND` 填该网卡 IP。若管理员安排的 HTTPS 端口是 8443，`RH_HTTPS_PORT=8443`，同时 Origin 必须是 `https://researchhub.example.org:8443`。

启动前确保所选 HTTPS 端口未被其他服务占用，按实验室规则放行授权网段，并启用 profile：

```bash
docker compose --profile tls config --quiet
docker compose --profile tls up -d --no-build
# 证书/配置语法检查
docker compose --profile tls exec edge nginx -t
```

在成员电脑打开 `https://researchhub.example.org`（换成实际地址），确认浏览器证书有效、登录成功。Cookie 已切换到 Secure，在 HTTP 隧道登录测试时需要重新把对应 `RH_*` 设置切回 HTTP 并重建后端，二者不应混淆。

证书续期后，让 Nginx 重新加载证书：

```bash
docker compose --profile tls exec edge nginx -s reload
```

不要通过修改浏览器证书验证、使用不可信证书或暴露数据库端口的方法绕过 HTTPS 配置。

## 9. 实时音视频、群组通话和会议纪要

WebSocket 信令已经由两层 Nginx 转发，普通消息和来电通知通过同源 HTTPS/WebSocket。实际媒体流使用 WebRTC，网络条件允许时直接连接。跨 NAT、校内网络隔离或 UDP 受限时，通常需要 TURN 中继。

若实验室已有可访问的 TURN 服务，在 `.env` 填该服务提供的连接：

```dotenv
IM_STUN_URL=stun:你的STUN地址:3478
IM_TURN_URL=turn:你的TURN地址:3478?transport=udp
IM_TURN_USERNAME=独立TURN用户名
IM_TURN_CREDENTIAL='独立TURN凭据'
```

或者使用随 Compose 提供的可选 `media` profile，实际中继地址必须从通话双方的浏览器可达。默认模板仅绑定本机，必须按分配到的网卡 IP 修改。如果服务器有 NAT 映射，须根据实际映射设置 `external-ip`，由网络管理员确认转发规则。以下只是配置步骤，不应在未授权的公网接口打开中继端口。

```bash
mkdir -p .turn
chmod 700 .turn
cp infra/turnserver.conf.example .turn/turnserver.conf
chmod 600 .turn/turnserver.conf
nano .turn/turnserver.conf
```

修改 `listening-ip`、`relay-ip`、`realm` 与 `user`，将默认占位密码替换为独立随机密码。仅放行授权客户端的 3478 TCP/UDP 与所选 UDP 中继端口范围（模板 49160–49200）。模板拒绝常见私网、回环与链路本地的中继目标，避免将公网 TURN 当作访问实验室内网的代理。如果实验室需要直接中继到特定内网终端，请由管理员按实际网络范围细化中继 ACL。示例没有启用 TURN TLS，若需要 `turns:`，使用有效证书并按 coturn 文档配置 TLS 端口。媒体仍通过 WebRTC 加密传输。参见 [coturn Docker 官方说明](https://github.com/coturn/coturn/blob/master/docker/coturn/README.md)。

将后端 `.env` 的 `IM_TURN_URL`、`IM_TURN_USERNAME`、`IM_TURN_CREDENTIAL` 设置为实际 TURN 地址和配置中的同一组凭据，然后：

```bash
docker compose --profile tls --profile media up -d --no-build
docker compose --profile media logs --tail=100 turn
```

如采用外部 HTTPS 反代，省略 `--profile tls`。TURN 凭据会按 WebRTC 协议交给已登录客户端，建议使用专门凭据、限制网络访问与中继资源；不使用邮件或者数据库的密码。用两个不同账户、两个实际客户端验证音频、摄像头、屏幕共享和跨网络通话。跨网络通话能否建立最终取决于实验室网络、TURN 可达性与浏览器权限。

会议纪要服务使用容器内 Faster Whisper CPU 版本转写音频，并调用当前启用的对话模型生成纪要。第一次转写可能需要下载模型权重。若服务器不能访问模型下载站点，可将事先下载的 Whisper multilingual base 权重目录放入宿主机 `.data/models/meeting-whisper-base`，该路径在 AI 容器内对应 `/app/.data/models/meeting-whisper-base`，通常包含 `model.bin`、配置、词表等文件。已有模型缓存会被复用。文档 RAG 的 Embedding 和 Docling 权重也保存在同一个持久模型目录。模型 API 和 SMTP 都需要服务器出站网络可达。

## 10. 数据持久化和安全边界

镜像只包含程序与运行时。容器删除/重建后仍使用原 MySQL/Redis 和 `RH_DATA_DIR` 绑定目录。表结构由 Flyway 管理，跨版本更新不要修改已经执行过的 SQL 迁移。数据库备份与 `.data` 应当成同一次恢复点一起管理。Qdrant local 只允许一个 AI 实例持有目录，可横向扩展 Worker，但不能同时启动两个持有同一 Qdrant 文件的 AI 服务。

项目保留以下安全边界：

- 所有管理接口沿用登录校验、管理员权限与 CSRF。同源 `RH_ALLOWED_ORIGINS` 按实际站点配置，不使用 `*`。
- 宿主机回环代理链覆盖浏览器提供的转发地址，Java 在 Docker 部署时只信任回环代理，使验证码/登录 IP 限流仍按真实访问 IP 计算。
- 私人文档、聊天图片等业务文件由后端授权读取，`.data` 不在 Nginx 静态资源根目录下。
- AI、Worker 和 GPU 采集使用独立服务凭据，内网 API 不通过公开前端转发。
- `.env`、证书、备份与模型主密钥仅由部署管理员保管，不提交到 Git。

## 11. 在服务器逐项验收功能

先执行 `./scripts/deploy-check.sh`，确认服务健康；浏览器中使用自己授权的测试账号和资料按表验收。测试需要真实邮件或模型调用时，仅使用自己的收件邮箱与测试文档。

| 模块 | 手动验证流程 |
| --- | --- |
| 登录、邮箱 | 原管理员密码登录；系统配置查看原模型与邮件配置；测试 SMTP 连接；验证码发送给自己的测试邮箱，登录、退出、刷新验证 | 
| 资料库 | 上传测试 PDF / Markdown，预览、目录定位、下载、收藏、头像与公共/私人权限 | 
| AI 问答 | 建立索引任务、查看状态、单篇问答、继续追问、检查引用、跨篇分析、SSE 过程中刷新 | 
| 任务调度 | 创建模拟任务、等待完成、取消与重试，刷新浏览器后查看原结果 | 
| 算力中心 | 真卡张数与指标持续更新；管理员发布开放时间；两个账号竞争同一时段，一笔成功；取消、续约、提前释放 | 
| 科研社区 | 测试笔记、图文评论、点赞/关注、签到定位、统计、管理员审核 | 
| 实验与报告 | 新建实验、写入指标、对比图、生成/编辑报告、导出 Markdown | 
| 消息中心 | 两账号添加好友、收发消息、图片与群聊；刷新后消息恢复，群权限正常 | 
| 音视频 | HTTPS 浏览器允许麦克风/摄像头，私聊/群聊呼叫、共享屏幕、静音和断线恢复；跨网络按 TURN 配置验证 | 
| 会议纪要 | 自己知情的测试通话开启纪要，录制短音频、完成转写和总结、回看时间戳并导出 | 
| 重启持久性 | 完成测试任务后 `docker compose restart`，刷新页面确认账号、文档、索引、预约和历史记录仍存在 | 

验证完毕后再让其他成员使用。邮件真实发送、付费模型、真实硬件、网络音视频均依赖你所在服务器与有效账号凭据，健康检查不能代替这些实测。

## 12. 日常维护、修改与更新镜像

### 查看运行状态

```bash
docker compose ps
docker compose logs --tail=100 backend
docker compose logs --tail=100 ai
docker compose logs --tail=100 worker
docker compose logs -f --tail=100 frontend
tmux capture-pane -p -t rh-gpu -S -30
```

`docker compose logs -f` 只查看日志。`docker compose restart backend` 重启现有容器；如果修改 `.env` 或 Compose 配置，则使用 `docker compose up -d --no-build` 重新创建需要变化的容器，`restart` 不会加载修改后的环境变量。参见 [Docker Compose restart](https://docs.docker.com/reference/cli/docker/compose/restart/)。

停止或重新启动全部业务服务：

```bash
docker compose stop
docker compose start
# 或移除业务容器后按当前配置重建：
docker compose down
docker compose up -d --no-build
```

使用 `tls` 或 `media` 的部署，请在相应命令加入开启的 `--profile tls` / `--profile media`。`down` 移除项目业务容器；宿主机原数据库与绑定数据目录依旧存在。没有必要使用 `down -v`、`docker system prune -a`、删除 `.data` 或清空 Redis。

### 更新项目代码

1. 先看当前镜像版本和正在执行的 AI 任务/会议，等待任务结束，备份数据库及相关持久文件。记录当前版本的 Compose 文件、镜像 tag 和服务配置。
2. 使用 `rsync` 或 Git 将新版源码同步到服务器，保留 `.env`、`.data`、`.tls`、`.turn`。新版本增加的配置键按 `.env.example` 合并。
3. 修改 `.env` 中 `RH_IMAGE_TAG=v2`，构建新版镜像：

```bash
docker compose config --quiet
docker compose build
```

4. 在维护窗口按依赖顺序停止旧容器，再启动新的容器。避免新旧 AI 同时打开同一 Qdrant 目录。

```bash
docker compose stop
docker compose up -d --no-build
./scripts/deploy-check.sh
```

5. 使用第 11 节对受影响功能做验收。GPU 采集器脚本若有更新，停止并重新启动 `rh-gpu` tmux 会话。

保留旧镜像以便回滚。原版本镜像与数据库结构兼容时，停止新容器，将 `RH_IMAGE_TAG` 改回之前 tag，使用 `docker compose up -d --no-build`。如果新版本包含已经应用的 Flyway 迁移，不能仅靠旧镜像回滚保证数据库兼容；需根据该迁移的设计决定是否还原部署前一致的数据库、Redis、文件及向量备份。恢复前做好当前数据备份，避免丢失更新后新增数据。

## 13. 需要离线打包时

推荐在实验室 Linux 机上构建镜像，避免个人 Mac 的 ARM 镜像与服务器 x86_64 不兼容。如果实验室服务器限制下载镜像，可在另一台兼容的构建机器打包，在目标机器加载。

同架构构建完成后导出（如服务器是普通 x86_64，应确认镜像架构为 amd64）：

```bash
docker image inspect researchhub/backend:v1 --format '{{.Os}}/{{.Architecture}}'
docker save -o researchhub-v1-images.tar \
  researchhub/backend:v1 researchhub/frontend:v1 researchhub/ai:v1
```

如果需要可选 `tls` 或 `media`，将对应 `nginx:1.28.0-alpine` 或 `coturn/coturn:4.7.0` 镜像也拉取并加入 `docker save`。ARM Mac 构建 x86_64 镜像时，Docker Desktop/Buildx 需要支持 amd64 构建，使用类似命令指定平台：

```bash
docker buildx build --platform linux/amd64 --load -t researchhub/backend:v1 ./backend
docker buildx build --platform linux/amd64 --load -t researchhub/frontend:v1 ./frontend
docker buildx build --platform linux/amd64 --load -t researchhub/ai:v1 ./ai-service
```

交叉构建尤其 Python 大镜像会较慢。打包产物与 `compose.yaml`、`infra/nginx/https.conf.template`、采集脚本及部署脚本一同上传，密钥与数据另行迁移。服务器上：

```bash
docker load -i researchhub-v1-images.tar
# .env 中 RH_IMAGE_TAG=v1，并完成 deploy-prepare。
docker compose up -d --no-build --pull never
```

镜像归档不包含 MySQL、Redis、文档、模型权重或主密钥。首次模型权重下载仍需网络或已有权重缓存。

## 14. 常见问题

| 现象 | 判断与处理 |
| --- | --- |
| `docker compose config` 提示 RH_UID / RH_GID 缺失 | 普通部署用户执行 `./scripts/deploy-prepare.sh` |
| Java 容器反复退出，日志提示数据库连接错误 | 检查 MySQL/Redis 地址、密码、已有服务状态；同机使用 127.0.0.1，保持 Linux host network |
| Flyway 校验失败 | 对比目标已有迁移记录与当前源码，勿修改已应用的历史 SQL，确认备份和版本对应关系 |
| `readiness` DOWN | 检查后端连接 MySQL/Redis 的状态，及 Flyway 是否完成 |
| 完整健康状态 DOWN，但 readiness UP | 查看邮箱配置与 SMTP 连通性；可在系统配置测试连接 |
| AI 启动报 Qdrant 文件锁 | 确认旧 AI 进程已退出；每份本地 Qdrant 目录只允许一个 AI 进程 |
| AI 首次索引/转写失败 | 检查 AI 容器日志、模型缓存权限、权重下载网络与可用内存 |
| 登录后写请求 403 或登录 Cookie 不保留 | 检查浏览器访问地址与 `RH_ALLOWED_ORIGINS` 一致、HTTPS 时 `RH_COOKIE_SECURE=true`，环境变更后重建 backend |
| 页面 502 / WebSocket 断开 | 检查 backend 是否健康、端口和反代 Upgrade/Connection 参数是否正确 |
| HTTPS 入口启动失败 | 检查证书与私钥路径/权限、证书是否配对、绑定 IP 与端口是否可用 |
| 视频只有信令无画面 | 检查 HTTPS、媒体权限、网络与 TURN 可达性；使用双方真实设备验证 |
| GPU 仍显示模拟数据 | 核对真实模式和自动登记开关，重建 backend 后重新执行 `gpu-agent.sh --once` |
| GPU 指标超过 90 秒未更新 | 检查 `tmux capture-pane -p -t rh-gpu -S -30`、`nvidia-smi` 与真实采集凭据 |
| Redis 恢复提示目标命名空间已有数据 | 已有业务服务应直接复用原数据，迁移则需针对空命名空间；勿清空共享 Redis |

## 15. 当前验证情况

本次本机实际完成 Compose 官方配置解析、Linux x86_64/Python 3.13 CPU 依赖解析、Java/Python 测试、前端生产构建、Nginx HTTP/TLS 代理、Redis 项目备份恢复与宿主机服务联通验证。详细结果见 [Docker 部署验收](DOCKER_DEPLOYMENT_RESULTS.md)。本机没有 Docker Engine，尚未执行完整 Linux 镜像构建和容器运行；实际实验室部署及第 11 节手动验收需在目标服务器执行。
