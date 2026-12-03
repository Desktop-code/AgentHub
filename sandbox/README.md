# 平台沙箱镜像与容器内执行代理

本目录是 `agenthub.workspace.sandbox` 的配套产物：平台指定的沙箱镜像、容器内常驻
执行代理，以及构建方式。模型不能选择镜像，也不能指定容器启动参数；镜像名与版本由
平台配置固定（默认 `agenthub/sandbox:0.1.0`，见 `application.yml`）。

## 组成

| 文件 | 作用 |
|------|------|
| `Dockerfile` | 基于 `python:3.12-alpine`，只装标准库代理，非 root 用户 |
| `agent/sandbox_agent.py` | 容器内常驻代理：监听 `/tmp/agenthub-agent.sock`，处理读写/列出/执行 |
| `agent/agentctl.py` | `docker exec` 入口：stdin 的 JSON 转发给常驻代理，响应写回 stdout |

## 构建

```bash
docker build -t agenthub/sandbox:0.1.0 sandbox/
```

平台首次为某会话创建容器时会检查本地镜像，缺失则按配置的版本拉取；离线环境请先
在本机构建或导入该镜像。

## 运行时约束（由 `SandboxContainers` 生成）

- 只挂载当前会话工作区到 `/workspace`，不挂宿主机其它目录与 `docker.sock`；
- 根文件系统只读，`/tmp` 为 tmpfs，唯一可写数据区是 `/workspace`；
- `--network none`：默认断网，本刀不做按工具声明放行出站；
- `--cap-drop ALL`、`no-new-privileges`、非 root 用户；
- `--cpus`、`--memory`、`--pids-limit`、可选 `--storage-opt size=` 限制资源；
- 平台通过 `docker exec -i` 与代理通信，不向宿主机暴露任何端口。

## 协议

一行 JSON 请求 → 一行 JSON 响应。操作：`ping` / `read` / `write` / `exists` /
`list` / `exec`。文件内容以 base64 传输；执行按参数数组直接 `exec`，不经过 shell，
超时杀整个进程组。代理会再校验一次路径与可执行后缀，作为平台门面之外的第二道防线。
