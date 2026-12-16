package com.agenthub.runtime.infra.sandbox;

import com.agenthub.runtime.domain.service.sandbox.WorkspaceAccessException;
import com.agenthub.runtime.domain.service.sandbox.SandboxMode;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceExecResult;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceFileEntry;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteMode;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * 容器沙箱后端：读写与执行都交给会话容器内的常驻执行代理。所属域：runtime 的 infra。
 *
 * <p><b>Docker 只活在这里（以及 {@link SandboxContainers}）</b>：业务工具、文件工具、
 * 结果落盘都不出现 docker 命令、镜像名或创建/销毁语义。
 *
 * <p>通信方式：平台通过 {@code docker exec -i} 把 JSON 交给容器内的一行客户端，
 * 客户端再连容器内 Unix socket 上的常驻代理。不向宿主机暴露任何端口。
 */
@Component
public class ContainerSandboxBackend implements WorkspaceSandboxBackend {

    private static final Logger log = LoggerFactory.getLogger(ContainerSandboxBackend.class);

    private final SandboxContainers containers;
    private final ObjectMapper json;

    /**
     * @param containers 容器池（懒启动、复用、回收）
     * @param json       容器内代理协议的 JSON 序列化器
     */
    public ContainerSandboxBackend(SandboxContainers containers, ObjectMapper json) {
        this.containers = containers;
        this.json = json;
    }

    @Override
    public SandboxMode mode() {
        return SandboxMode.CONTAINER;
    }

    @Override
    public WorkspaceWriteResult write(String sessionKey, Path root, String relative, byte[] content,
                                      WorkspaceWriteMode writeMode, long maxBytes) {
        ObjectNode request = json.createObjectNode();
        request.put("op", "write");
        request.put("path", relative);
        request.put("data", Base64.getEncoder().encodeToString(content));
        request.put("mode", writeMode.name());
        request.put("maxBytes", maxBytes);
        JsonNode response = call(sessionKey, root, request, Duration.ofSeconds(30));
        return new WorkspaceWriteResult(
                response.path("relativePath").asText(relative),
                response.path("writtenBytes").asLong(content.length),
                response.path("totalSize").asLong(content.length));
    }

    @Override
    public byte[] read(String sessionKey, Path root, String relative, long maxBytes) {
        ObjectNode request = json.createObjectNode();
        request.put("op", "read");
        request.put("path", relative);
        request.put("maxBytes", maxBytes);
        JsonNode response = call(sessionKey, root, request, Duration.ofSeconds(30));
        String data = response.path("data").asText("");
        try {
            return Base64.getDecoder().decode(data);
        } catch (IllegalArgumentException ex) {
            throw new SandboxUnavailableException("沙箱执行代理返回了无法解析的文件内容");
        }
    }

    @Override
    public boolean exists(String sessionKey, Path root, String relative) {
        ObjectNode request = json.createObjectNode();
        request.put("op", "exists");
        request.put("path", relative);
        JsonNode response = call(sessionKey, root, request, Duration.ofSeconds(15));
        return response.path("exists").asBoolean(false);
    }

    @Override
    public List<WorkspaceFileEntry> list(String sessionKey, Path root, int maxDepth, int maxEntries) {
        ObjectNode request = json.createObjectNode();
        request.put("op", "list");
        request.put("maxDepth", Math.max(1, maxDepth));
        request.put("maxEntries", Math.max(1, maxEntries));
        JsonNode response = call(sessionKey, root, request, Duration.ofSeconds(30));
        List<WorkspaceFileEntry> entries = new ArrayList<>();
        JsonNode array = response.path("entries");
        if (array.isArray()) {
            for (JsonNode node : array) {
                long size = node.path("size").asLong(-1L);
                Instant modified = node.hasNonNull("modifiedAt")
                        ? Instant.ofEpochMilli(node.path("modifiedAt").asLong()) : null;
                entries.add(new WorkspaceFileEntry(node.path("path").asText(""), size, modified));
            }
        }
        return entries;
    }

    @Override
    public WorkspaceExecResult exec(String sessionKey, Path root, List<String> command, Duration timeout) {
        Duration limit = timeout == null || timeout.isNegative() || timeout.isZero()
                ? Duration.ofSeconds(30) : timeout;
        ObjectNode request = json.createObjectNode();
        request.put("op", "exec");
        ArrayNode array = request.putArray("command");
        for (String item : command) {
            array.add(item);
        }
        request.put("timeoutMs", limit.toMillis());
        JsonNode response = call(sessionKey, root, request, limit);
        return new WorkspaceExecResult(
                response.path("exitCode").asInt(-1),
                decode(response.path("stdout").asText("")),
                decode(response.path("stderr").asText("")),
                response.path("timedOut").asBoolean(false));
    }

    /**
     * 发一次代理请求并统一处理响应。
     *
     * @param sessionKey 会话键
     * @param root       宿主工作区根（挂载源）
     * @param request    请求 JSON
     * @param timeout    时限
     * @return 代理响应中的 data 部分之外的完整 JSON
     */
    private JsonNode call(String sessionKey, Path root, ObjectNode request, Duration timeout) {
        String payload;
        try {
            payload = json.writeValueAsString(request);
        } catch (Exception ex) {
            throw new WorkspaceAccessException("沙箱请求序列化失败，请稍后重试。");
        }
        DockerEngine.ProcessResult result = containers.execInContainer(sessionKey, root, payload, timeout);
        String stdout = result.stdout();
        JsonNode response;
        try {
            response = json.readTree(stdout);
        } catch (Exception ex) {
            log.warn("[Agent][sandbox] 执行代理响应无法解析 exit={} err={}",
                    result.exitCode(), brief(result.stderr()));
            throw new SandboxUnavailableException("沙箱执行代理响应异常");
        }
        if (!response.path("ok").asBoolean(false)) {
            // 代理返回的业务拒绝（越界、文件已存在、超限）直接转成可读异常，不触发降级
            throw new WorkspaceAccessException(response.path("error").asText("沙箱操作被拒绝。"));
        }
        return response;
    }

    private static byte[] decode(String base64) {
        if (base64 == null || base64.isEmpty()) {
            return new byte[0];
        }
        try {
            return Base64.getDecoder().decode(base64);
        } catch (IllegalArgumentException ex) {
            return new byte[0];
        }
    }

    private static String brief(String text) {
        if (text == null) {
            return "";
        }
        String flat = text.replace('\r', ' ').replace('\n', ' ').trim();
        return flat.length() <= 200 ? flat : flat.substring(0, 200) + "…";
    }
}
