package com.agenthub.runtime.infra.sandbox;

import com.agenthub.runtime.domain.service.sandbox.WorkspaceAccessException;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceErrorTexts;
import com.agenthub.runtime.domain.service.sandbox.SandboxMode;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceExecResult;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceFileEntry;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteMode;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteResult;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceSandbox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * 目录沙箱后端：宿主 NIO 读写，行为与改前目录隔离一致。所属域：runtime 的 infra。
 *
 * <p>只被门面调用。执行接口明确拒绝：宿主进程内跑命令正是本刀要避免的事，
 * 目录后端不提供「用平台权限执行模型给的代码」的能力。
 */
@Component
public class DirectorySandboxBackend implements WorkspaceSandboxBackend {

    private static final Logger log = LoggerFactory.getLogger(DirectorySandboxBackend.class);

    @Override
    public SandboxMode mode() {
        return SandboxMode.DIRECTORY;
    }

    @Override
    public WorkspaceWriteResult write(String sessionKey, Path root, String relative, byte[] content,
                                      WorkspaceWriteMode writeMode, long maxBytes) {
        Path target = resolve(root, relative);
        try {
            Files.createDirectories(target.getParent());
            boolean append = writeMode == WorkspaceWriteMode.APPEND;
            long existing = Files.isRegularFile(target) ? Files.size(target) : 0L;
            long base = append ? existing : 0L;
            // 上限只按写完后的体积算：覆盖写不把旧文件体积算进去，否则无法用更短内容替换大文件
            if (maxBytes > 0 && base + content.length > maxBytes) {
                throw new WorkspaceAccessException("文件会超过单文件上限 " + maxBytes + " 字节，请拆分或精简内容。");
            }
            StandardOpenOption[] options = optionsFor(writeMode);
            Files.write(target, content, options);
            long total = Files.size(target);
            return new WorkspaceWriteResult(relative, content.length, total);
        } catch (FileAlreadyExistsException ex) {
            throw new WorkspaceAccessException("文件已存在：/workspace/" + relative + "，请换一个文件名。");
        } catch (WorkspaceAccessException ex) {
            throw ex;
        } catch (IOException ex) {
            log.warn("[Agent][sandbox] directory write failed file={} err={}", relative,
                    WorkspaceErrorTexts.scrub(ex.getMessage()));
            throw new WorkspaceAccessException("磁盘写入异常，请稍后重试或换一个文件名。");
        }
    }

    @Override
    public byte[] read(String sessionKey, Path root, String relative, long maxBytes) {
        Path target = resolve(root, relative);
        if (!Files.isRegularFile(target)) {
            if (Files.isDirectory(target)) {
                throw new WorkspaceAccessException("「/workspace/" + relative + "」是一个目录，不能当文件读取。");
            }
            throw new WorkspaceAccessException("文件不存在：/workspace/" + relative);
        }
        try {
            long size = Files.size(target);
            if (maxBytes > 0 && size > maxBytes) {
                throw new WorkspaceAccessException("文件过大（" + size + " 字节），超出单次读取上限，请拆分。");
            }
            return Files.readAllBytes(target);
        } catch (WorkspaceAccessException ex) {
            throw ex;
        } catch (IOException ex) {
            log.warn("[Agent][sandbox] directory read failed file={} err={}", relative,
                    WorkspaceErrorTexts.scrub(ex.getMessage()));
            throw new WorkspaceAccessException("文件读取异常，请稍后重试。");
        }
    }

    @Override
    public boolean exists(String sessionKey, Path root, String relative) {
        return Files.exists(resolve(root, relative));
    }

    @Override
    public List<WorkspaceFileEntry> list(String sessionKey, Path root, int maxDepth, int maxEntries) {
        List<WorkspaceFileEntry> entries = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root, Math.max(1, maxDepth))) {
            List<Path> files = walk.filter(Files::isRegularFile)
                    .sorted(Comparator.comparing(path -> WorkspaceSandbox.relativeOf(root, path)
                            .toLowerCase(Locale.ROOT)))
                    .toList();
            for (Path path : files) {
                if (entries.size() >= Math.max(1, maxEntries)) {
                    break;
                }
                entries.add(toEntry(root, path));
            }
            return entries;
        } catch (IOException ex) {
            log.warn("[Agent][sandbox] directory list failed err={}", WorkspaceErrorTexts.scrub(ex.getMessage()));
            throw new WorkspaceAccessException("工作区目录读取异常，请稍后重试。");
        }
    }

    @Override
    public WorkspaceExecResult exec(String sessionKey, Path root, List<String> command, Duration timeout) {
        // 不在宿主进程里执行模型给的命令：目录隔离没有系统级边界
        throw new WorkspaceAccessException("当前为目录隔离，不能在沙箱内执行命令。需要执行请启用容器隔离。");
    }

    /**
     * 在已校验的根下拼出目标路径；门面已完成越界校验，这里只做最后一道防御。
     */
    private static Path resolve(Path root, String relative) {
        Path target = root.resolve(relative).normalize();
        if (!target.startsWith(root)) {
            throw new WorkspaceAccessException("路径越界：只允许读写 /workspace/ 下的文件。");
        }
        return target;
    }

    private static StandardOpenOption[] optionsFor(WorkspaceWriteMode mode) {
        if (mode == WorkspaceWriteMode.APPEND) {
            return new StandardOpenOption[]{StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.APPEND};
        }
        if (mode == WorkspaceWriteMode.CREATE_NEW) {
            return new StandardOpenOption[]{StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE};
        }
        return new StandardOpenOption[]{StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING};
    }

    private static WorkspaceFileEntry toEntry(Path root, Path path) {
        long size = -1L;
        Instant modified = null;
        try {
            size = Files.size(path);
            FileTime time = Files.getLastModifiedTime(path);
            modified = time == null ? null : time.toInstant();
        } catch (IOException ignored) {
            // 单个文件取属性失败不影响整份清单
        }
        return new WorkspaceFileEntry(WorkspaceSandbox.relativeOf(root, path), size, modified);
    }
}
