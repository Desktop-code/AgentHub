#!/usr/bin/env python3
"""AgentHub 沙箱容器内的最小常驻执行代理。

职责：
- 在容器内监听一个 Unix domain socket（不暴露任何宿主端口），按行收发 JSON；
- 提供 read / write / exists / list / exec / ping 六个操作；
- 所有路径只允许落在挂载的工作区（默认 /workspace）内，拒绝绝对路径、`..`、
  符号链接越界与可执行后缀，作为平台门面校验之外的第二道防线。

约束：
- 根文件系统是只读的，唯一可写位置是挂载工作区与平台挂载的 tmpfs `/tmp`；
- 不联网（容器以 `--network none` 启动），本代理也不发起任何出站连接；
- 执行命令不经过 shell，按参数数组直接 exec，避免拼接注入。

线程模型：每个来自 `docker exec` 的客户端连接一个线程；同一会话的并发请求
可能同时到达，文件操作本身由操作系统保证原子性，代理只做校验与转发。
"""

from __future__ import annotations

import base64
import json
import os
import signal
import socketserver
import stat
import subprocess
import sys
import time
import traceback

# 工作区在容器内的固定挂载点；平台通过 --workdir 与 -v 保证一致。
WORKSPACE = os.path.realpath(os.environ.get("AGENTHUB_WORKSPACE", "/workspace"))
# 平台与容器内客户端之间的本地 socket；只存在于容器内，不映射到宿主机。
SOCKET_PATH = os.environ.get("AGENTHUB_AGENT_SOCKET", "/tmp/agenthub-agent.sock")
# 单行请求的上限：平台侧单文件上限是 4 MiB，base64 后约 5.4 MiB，留足余量。
MAX_LINE_BYTES = 16 * 1024 * 1024
# 单次执行输出上限，避免把容器内存或 docker exec 管道打爆。
MAX_OUTPUT_BYTES = 2 * 1024 * 1024
# 单次执行时限上限，平台侧一般传 30 秒；这里兜底防止模型传入超大值。
MAX_EXEC_TIMEOUT_MS = 10 * 60 * 1000
# 与平台 WorkspaceSandbox 保持同一份黑名单，防止两侧规则漂移。
BLOCKED_SUFFIXES = {
    ".sh", ".bash", ".zsh", ".bat", ".cmd", ".ps1", ".psm1",
    ".exe", ".com", ".scr", ".msi", ".dll", ".sys", ".jar", ".war",
    ".vbs", ".vbe", ".jse", ".wsf", ".wsh", ".hta", ".cpl", ".lnk", ".reg",
}


class SandboxError(Exception):
    """代理侧可读拒绝：转成 `ok=false` 返回平台，不触发降级。"""


def _virtual(relative: str) -> str:
    """统一返回给平台的虚拟路径形式，始终以 /workspace/ 开头。"""
    return "/workspace/" + relative if relative else "/workspace"


def _normalize_relative(raw: str) -> str:
    """把模型可能传入的 `/workspace/x`、`workspace\\x` 统一成相对路径。"""
    if raw is None:
        raise SandboxError("文件名不能为空。")
    value = str(raw).strip().replace("\\", "/")
    if value.startswith("/workspace/"):
        value = value[len("/workspace/"):]
    elif value.startswith("workspace/"):
        value = value[len("workspace/"):]
    if not value:
        raise SandboxError("文件名不能为空。")
    if "\x00" in value:
        raise SandboxError("文件名包含非法字符。")
    if value.startswith("/"):
        raise SandboxError("只允许 /workspace/ 下的相对文件名，不要以 / 开头。")
    if ":" in value:
        raise SandboxError("文件名不能包含冒号，只允许 /workspace/ 下的相对路径。")
    parts = value.split("/")
    if any(part == ".." for part in parts):
        raise SandboxError("文件名不能包含 ..，禁止跨越工作目录。")
    if any(part == "" for part in parts):
        raise SandboxError("文件名包含空路径段，请使用 a/b.md 这样的相对路径。")
    return value


def _resolve(raw: str) -> tuple[str, str]:
    """解析并校验目标路径，返回 (相对路径, 真实绝对路径)。

    使用 realpath 解析已存在的符号链接；任何指到工作区之外的链接都会在这里被拒绝。
    对尚不存在的文件，realpath 仍会解析其已存在的父目录，能挡住父目录是越界链接的情况。
    """
    relative = _normalize_relative(raw)
    target = os.path.realpath(os.path.join(WORKSPACE, relative))
    if target == WORKSPACE or not target.startswith(WORKSPACE + os.sep):
        raise SandboxError("路径越界：只允许读写 /workspace/ 下的文件。")
    return relative, target


def _reject_executable(relative: str) -> None:
    """与平台一致的脚本/可执行后缀黑名单，防止容器内落盘脚本再被执行。"""
    name = relative.rsplit("/", 1)[-1].lower().rstrip(". ")
    dot = name.rfind(".")
    if dot < 0:
        return
    suffix = "." + name[dot + 1:]
    if suffix in BLOCKED_SUFFIXES:
        raise SandboxError(
            "禁止写入可执行或脚本文件（" + suffix + "），请改用 .md / .txt / .json 等文本后缀。"
        )


def _decode_data(value: str) -> bytes:
    """平台以 base64 传输文件内容，避免 JSON 转义与二进制编码问题。"""
    try:
        return base64.b64decode(value or "", validate=True)
    except Exception as exc:  # noqa: BLE001 - 统一转成可读拒绝
        raise SandboxError("文件内容编码无法解析。") from exc


def op_write(request: dict) -> dict:
    """写入工作区文件，支持覆盖 / 追加 / 仅新建，并强制单文件上限。"""
    relative, target = _resolve(request.get("path"))
    _reject_executable(relative)
    content = _decode_data(request.get("data", ""))
    mode = str(request.get("mode") or "OVERWRITE").upper()
    max_bytes = int(request.get("maxBytes") or 0)

    parent = os.path.dirname(target)
    os.makedirs(parent, exist_ok=True)
    # 目录创建后再确认一次：防止父目录链上出现指向工作区外的符号链接。
    real_parent = os.path.realpath(parent)
    if real_parent != WORKSPACE and not real_parent.startswith(WORKSPACE + os.sep):
        raise SandboxError("路径越界：只允许读写 /workspace/ 下的文件。")

    exists = os.path.isfile(target)
    if mode == "CREATE_NEW" and exists:
        raise SandboxError("文件已存在：" + _virtual(relative) + "，请换一个文件名。")
    existing = os.path.getsize(target) if exists else 0
    base = existing if mode == "APPEND" else 0
    if max_bytes > 0 and base + len(content) > max_bytes:
        raise SandboxError("文件会超过单文件上限 " + str(max_bytes) + " 字节，请拆分或精简内容。")

    file_mode = "ab" if mode == "APPEND" else "wb"
    with open(target, file_mode) as handle:
        handle.write(content)
    return {
        "ok": True,
        "relativePath": relative,
        "writtenBytes": len(content),
        "totalSize": os.path.getsize(target),
    }


def op_read(request: dict) -> dict:
    """读取工作区文件原始字节，超过调用方上限直接拒绝，避免把大文件读进堆。"""
    relative, target = _resolve(request.get("path"))
    if os.path.isdir(target):
        raise SandboxError("「" + _virtual(relative) + "」是一个目录，不能当文件读取。")
    if not os.path.isfile(target):
        raise SandboxError("文件不存在：" + _virtual(relative))
    size = os.path.getsize(target)
    max_bytes = int(request.get("maxBytes") or 0)
    if max_bytes > 0 and size > max_bytes:
        raise SandboxError("文件过大（" + str(size) + " 字节），超出单次读取上限，请拆分。")
    with open(target, "rb") as handle:
        data = handle.read()
    return {"ok": True, "data": base64.b64encode(data).decode("ascii")}


def op_exists(request: dict) -> dict:
    """判断工作区条目是否存在；不跟随越界符号链接。"""
    _, target = _resolve(request.get("path"))
    return {"ok": True, "exists": os.path.exists(target)}


def op_list(request: dict) -> dict:
    """列出工作区普通文件；不跟随符号链接，按相对路径排序后截断。"""
    max_depth = max(1, int(request.get("maxDepth") or 3))
    max_entries = max(1, int(request.get("maxEntries") or 200))
    entries: list[dict] = []
    for current, dirs, files in os.walk(WORKSPACE, followlinks=False):
        depth = os.path.relpath(current, WORKSPACE).count(os.sep)
        # 与平台 Files.walk(root, maxDepth) 对齐：文件最多到 maxDepth 层
        if depth >= max_depth - 1:
            dirs[:] = []
        # 跳过指向工作区外的目录链接，避免 walk 越界
        dirs[:] = [
            name for name in dirs
            if not os.path.islink(os.path.join(current, name))
        ]
        for name in files:
            full = os.path.join(current, name)
            if os.path.islink(full) or not os.path.isfile(full):
                continue
            relative = os.path.relpath(full, WORKSPACE).replace(os.sep, "/")
            try:
                info = os.stat(full)
            except OSError:
                continue
            entries.append({
                "path": relative,
                "size": info.st_size,
                "modifiedAt": int(info.st_mtime * 1000),
            })
    entries.sort(key=lambda item: item["path"].lower())
    return {"ok": True, "entries": entries[:max_entries]}


def op_exec(request: dict) -> dict:
    """在容器内执行命令：不走 shell、工作目录固定为工作区、超时杀整个进程组。"""
    command = request.get("command") or []
    if not isinstance(command, list) or not command:
        raise SandboxError("执行命令不能为空。")
    args = [str(item) for item in command]
    timeout_ms = int(request.get("timeoutMs") or 30000)
    timeout_ms = max(1000, min(timeout_ms, MAX_EXEC_TIMEOUT_MS))

    # 最小环境：不继承平台变量，避免密钥/凭据随执行环境泄露。
    env = {
        "PATH": "/usr/local/bin:/usr/local/sbin:/usr/bin:/bin:/sbin",
        "HOME": "/tmp",
        "TMPDIR": "/tmp",
        "LANG": "C.UTF-8",
        "LC_ALL": "C.UTF-8",
    }
    started = time.time()
    process = subprocess.Popen(
        args,
        cwd=WORKSPACE,
        env=env,
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        start_new_session=True,
    )
    timed_out = False
    try:
        out, err = process.communicate(timeout=timeout_ms / 1000.0)
    except subprocess.TimeoutExpired:
        timed_out = True
        # 杀掉整个进程组，避免子进程存活把容器拖住
        try:
            os.killpg(os.getpgid(process.pid), signal.SIGKILL)
        except OSError:
            process.kill()
        out, err = process.communicate()
    exit_code = -9 if timed_out else process.returncode

    return {
        "ok": True,
        "exitCode": int(exit_code if exit_code is not None else -1),
        "stdout": base64.b64encode(_truncate(out)).decode("ascii"),
        "stderr": base64.b64encode(_truncate(err)).decode("ascii"),
        "timedOut": timed_out,
        "elapsedMs": int((time.time() - started) * 1000),
    }


def _truncate(payload: bytes) -> bytes:
    """限制单次输出体积，超出部分截断并留一行可读提示。"""
    if len(payload) <= MAX_OUTPUT_BYTES:
        return payload
    return payload[:MAX_OUTPUT_BYTES] + b"\n...[output truncated by sandbox agent]\n"


def handle(request: dict) -> dict:
    """按 op 分发；未知操作明确拒绝，不静默成功。"""
    op = request.get("op")
    if op == "ping":
        return {"ok": True, "workspace": WORKSPACE}
    handlers = {
        "write": op_write,
        "read": op_read,
        "exists": op_exists,
        "list": op_list,
        "exec": op_exec,
    }
    handler = handlers.get(op)
    if handler is None:
        raise SandboxError("未知的沙箱操作：" + str(op))
    return handler(request)


class RequestHandler(socketserver.StreamRequestHandler):
    """处理一次 `docker exec` 客户端请求：读一行 JSON，回一行 JSON。"""

    def handle(self) -> None:
        line = self.rfile.readline(MAX_LINE_BYTES)
        if not line:
            return
        try:
            request = json.loads(line.decode("utf-8"))
            response = handle(request)
        except SandboxError as exc:
            response = {"ok": False, "error": str(exc)}
        except Exception:  # noqa: BLE001 - 代理不能因单个请求崩溃退出
            traceback.print_exc(file=sys.stderr)
            response = {"ok": False, "error": "沙箱执行代理内部错误。"}
        self.wfile.write(json.dumps(response, ensure_ascii=False).encode("utf-8") + b"\n")
        self.wfile.flush()


class Server(socketserver.ThreadingUnixStreamServer):
    """并发接收请求；daemon 线程不影响主进程退出。"""

    daemon_threads = True
    allow_reuse_address = True


def main() -> int:
    """启动常驻代理，等待平台通过 docker exec 发来的请求。"""
    if not os.path.isdir(WORKSPACE):
        print("沙箱工作区不存在：" + WORKSPACE, file=sys.stderr)
        return 2
    # 上一次异常退出可能留下 socket 文件；根文件系统只读时只有 /tmp 可写。
    try:
        if stat.S_ISSOCK(os.stat(SOCKET_PATH).st_mode):
            os.unlink(SOCKET_PATH)
    except FileNotFoundError:
        pass
    except OSError:
        # 无法清理就让 bind 失败后由平台报不可用，绝不静默换路径
        pass
    with Server(SOCKET_PATH, RequestHandler) as server:
        os.chmod(SOCKET_PATH, 0o600)
        print("agenthub sandbox agent ready workspace=" + WORKSPACE, file=sys.stderr)
        server.serve_forever()
    return 0


if __name__ == "__main__":
    sys.exit(main())
