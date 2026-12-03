#!/usr/bin/env python3
"""AgentHub 沙箱容器内的客户端入口。

平台通过 `docker exec -i <container> python -B /opt/agenthub/agentctl.py` 调用本脚本：
标准输入是一行请求 JSON，脚本连容器内 Unix socket 上的常驻代理，把响应原样写到
标准输出。这样平台不需要把任何端口映射到宿主机，也无需在宿主机装容器内工具链。

退出码约定：
- 0：拿到了代理响应（业务拒绝也在 JSON 里，由平台解析）；
- 3：连不上常驻代理；
- 4：请求或响应无法解析。
"""

from __future__ import annotations

import os
import socket
import sys

# 与 sandbox_agent.py 使用同一路径；只存在于容器内。
SOCKET_PATH = os.environ.get("AGENTHUB_AGENT_SOCKET", "/tmp/agenthub-agent.sock")
# 与代理侧一致的单行上限。
MAX_LINE_BYTES = 16 * 1024 * 1024


def main() -> int:
    """转发一次请求：stdin → socket → stdout。"""
    payload = sys.stdin.buffer.read(MAX_LINE_BYTES)
    if not payload:
        sys.stderr.write("empty request\n")
        return 4
    if not payload.endswith(b"\n"):
        payload += b"\n"

    client = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    client.settimeout(120.0)
    try:
        client.connect(SOCKET_PATH)
    except OSError as exc:
        sys.stderr.write("sandbox agent unavailable: " + str(exc) + "\n")
        client.close()
        return 3
    try:
        client.sendall(payload)
        chunks: list[bytes] = []
        total = 0
        while True:
            chunk = client.recv(65536)
            if not chunk:
                break
            chunks.append(chunk)
            total += len(chunk)
            if total > MAX_LINE_BYTES:
                sys.stderr.write("sandbox response too large\n")
                return 4
            if chunk.endswith(b"\n"):
                break
        response = b"".join(chunks)
    finally:
        client.close()

    if not response:
        sys.stderr.write("empty response from sandbox agent\n")
        return 4
    sys.stdout.buffer.write(response)
    sys.stdout.buffer.flush()
    return 0


if __name__ == "__main__":
    sys.exit(main())
