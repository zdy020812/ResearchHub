# 单服务器五卡 GPU 采集接入

真实校园服务器接入按用户要求暂缓，计划等 ResearchHub 部署到租用服务器后再经公网 HTTPS POST 上报。当前 M5 使用一台模拟服务器、五张5090；真实与模拟设备分别登记。下面步骤保留供未来部署使用。一个真实采集进程可读取五张卡，每30秒上报；超过90秒未收到新数据视为未知。

## 先在服务器验证采集

在个人电脑连上校园 VPN、SSH 可用时，将脚本复制到服务器：

```bash
scp infra/gpu_agent.py 你的用户名@你的服务器地址:~/researchhub-gpu-agent.py
```

然后在服务器上执行：

```bash
python3 ~/researchhub-gpu-agent.py --probe
```

预期打印 **5 行**，每行包含 GPU 索引、型号、稳定 UUID、显存、利用率和温度。该命令只运行 `nvidia-smi`，不联网，也不需要 root。请先确认在实验室服务器上进行只读指标采集符合实验室管理要求。不采集用户姓名、进程命令行、模型文件或训练路径。

## 部署后的接收地址与设备登记

ResearchHub 部署到租用服务器后，通过域名和有效HTTPS证书提供 `/internal/gpu/telemetry` 接口；校园服务器主动发POST，不需要公网SSH入口。先在校园服务器测试该HTTPS地址是否可达。

管理员在「算力中心 → GPU管理」登记真实服务器，默认标识 `lab-gpu-01`，与服务端 `GPU_REAL_SERVER_ID` 保持一致。再按 `nvidia-smi` 的真实UUID、编号、型号和显存总量登记五张真实显卡，接收端不会接受未登记或与登记信息不一致的设备。随后停止模拟采集，并为真实设备另行发布预约时段；历史演示预约继续保留在模拟设备下。

服务端 `GPU_AGENT_TOKEN` 是真实采集专用凭据，必须与 `GPU_MOCK_TOKEN` 不同。部署时把真实凭据复制到服务器本机配置文件，不在聊天或源码中公开。当前个人电脑仅监听回环地址，尚不能接受校园服务器直接上报；本阶段不配置Tailscale或公网入口。

## 配置并上报

服务端忽略 Git 的 `.env` 中准备 `GPU_AGENT_TOKEN`。不要把它发到聊天或提交 Git。将其内容通过自己的安全方式写到服务器 `~/.researchhub-gpu-agent.env`（文件权限 600）：

```bash
umask 077
nano ~/.researchhub-gpu-agent.env
```

文件内容：

```text
RESEARCHHUB_URL=https://你的ResearchHub部署域名
GPU_AGENT_TOKEN=从部署服务端安全配置中复制的值
GPU_SERVER_ID=lab-gpu-01
```

在服务器执行：

```bash
chmod 600 ~/.researchhub-gpu-agent.env
set -a
source ~/.researchhub-gpu-agent.env
set +a
python3 ~/researchhub-gpu-agent.py --once
```

成功会打印「已上报 5 张 GPU」。随后继续前台运行 `python3 ~/researchhub-gpu-agent.py`，每 30 秒上报；稳定运行后再配置 systemd 用户服务。不要把 token 直接放入命令行参数或日志。若服务端 ResearchHub 重启，只需保持同一个 HTTPS 入口，采集器会下一轮恢复。

登录部署后的 ResearchHub，打开「算力中心」 检查五张卡及「最近上报」时间。后端的 `GET /api/resources/gpus` 需要登录；`POST /internal/gpu/telemetry` 只接受带时间戳、随机数和 HMAC 签名的批次，重复、过期或无效签名会被拒绝。上报仅包含 GPU 指标，不提供 SSH 凭据或远程命令能力。
