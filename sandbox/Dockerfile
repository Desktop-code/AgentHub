# AgentHub 平台专用沙箱镜像。
#
# 只包含一个最小执行代理（Python 标准库，无第三方依赖）：
# - 平台通过 `docker exec -i` 调用 agentctl.py，再由它连容器内 Unix socket；
# - 不映射宿主端口、不联网、根文件系统只读，唯一可写区是挂载的 /workspace 与 /tmp。
#
# 构建：docker build -t agenthub/sandbox:0.1.0 sandbox/
FROM python:3.12-alpine

# 固定非 root 用户；平台在 Linux 上会用宿主工作区属主的 uid:gid 覆盖（--user），
# 保证挂载目录可写，同时不引入额外权能。
RUN addgroup -g 10001 -S sandbox \
    && adduser -S -D -H -u 10001 -G sandbox sandbox

COPY agent/ /opt/agenthub/

# 代理脚本只读；容器内没有任何需要写系统目录的步骤。
RUN chmod 0555 /opt/agenthub/*.py \
    && mkdir -p /workspace \
    && chown sandbox:sandbox /workspace

ENV PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    AGENTHUB_WORKSPACE=/workspace \
    AGENTHUB_AGENT_SOCKET=/tmp/agenthub-agent.sock

# 平台会用 --read-only 启动并挂 tmpfs 到 /tmp；这里声明只为镜像自检时可用。
VOLUME ["/workspace"]

USER 10001:10001
WORKDIR /workspace

# 常驻代理：等平台就绪探测通过后才会收到读写/执行请求。
CMD ["python", "-B", "/opt/agenthub/sandbox_agent.py"]
