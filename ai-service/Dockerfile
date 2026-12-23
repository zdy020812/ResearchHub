FROM python:3.13-slim-bookworm
WORKDIR /app/ai-service
ENV PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1 PIP_DISABLE_PIP_VERSION_CHECK=1
# Docling、ONNX 和 PyAV/faster-whisper 所需的 CPU 运行库。
RUN apt-get update && apt-get install -y --no-install-recommends \
    ca-certificates libgomp1 libglib2.0-0 libgl1 libstdc++6 fontconfig fonts-noto-cjk tzdata \
    && rm -rf /var/lib/apt/lists/*

COPY requirements.txt requirements.lock ./
# CPU PyTorch 避免下载 CUDA 大型运行时，也避免占用实验室预约的显卡。
# lock 来自已验收环境，作为约束使用，让 pip 补齐 Linux 特有依赖。
RUN pip install --no-cache-dir --index-url https://pypi.org/simple \
    --extra-index-url https://download.pytorch.org/whl/cpu \
    torch==2.15.0+cpu torchvision==0.29.2+cpu -r requirements.txt -c requirements.lock \
    && pip check \
    && python -c "import torch, torchvision, docling, onnxruntime, faster_whisper, av; assert torch.version.cuda is None"

COPY *.py ./
RUN mkdir -p /app/.data/models /app/.data/qdrant /app/.data/parsed \
    && chown -R 10001:10001 /app/.data
ENV HOME=/tmp
USER 10001
CMD ["python", "run_service.py"]
