package com.agenthub.runtime.application.workspace;

import com.agenthub.runtime.domain.model.WorkspaceManifestEntry;
import com.agenthub.runtime.domain.repository.WorkspaceManifestRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 某一次运行上交到会话根的产物清单（只读）。所属域：runtime 的 application。
 *
 * <p>职责：按「会话键 + 运行类型 + 运行编号」从清单里取这一次运行真正交出去的逻辑路径，
 * 供「同一会话里接着上一轮结果继续做」时判断该带哪些文件。
 *
 * <p>为什么按运行编号而不是按文件名：文件名与业务无关，只有清单上的来源信息能说明
 * 「这份文件是哪一次运行产出的」，据此才能把范围收窄到上一轮，而不是把会话里所有旧文件都带上。
 *
 * <p>边界：只读清单，不落库、不读文件正文、不判断相关性；失败一律按「没有产物」处理，
 * 因为调用方只是在决定要不要带上已有结果，读不到就退回全新的运行，不影响主路径可用性。
 */
@Component
public class WorkspaceRunArtifacts {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceRunArtifacts.class);

    private final WorkspaceManifestRepository manifests;

    /**
     * @param manifests 会话文件清单仓储
     */
    public WorkspaceRunArtifacts(WorkspaceManifestRepository manifests) {
        this.manifests = manifests;
    }

    /**
     * 取某一次运行上交的文件逻辑路径（按清单顺序）。
     *
     * @param sessionKey 归一化会话键，如 {@code trial-1005}
     * @param runKind    运行类型码，如 {@code WORKFLOW}
     * @param runId      运行编号；可空
     * @return 逻辑路径；没有产物或读取失败时为空表
     */
    public List<String> producedFiles(String sessionKey, String runKind, String runId) {
        if (sessionKey == null || sessionKey.isBlank() || runKind == null || runKind.isBlank()
                || runId == null || runId.isBlank()) {
            return List.of();
        }
        List<WorkspaceManifestEntry> rows;
        try {
            rows = manifests.activeBySession(sessionKey);
        } catch (RuntimeException ex) {
            log.warn("[Agent][workspace] 读取运行产物清单失败 session={} type={} cause={}",
                    sessionKey, ex.getClass().getSimpleName(), brief(ex.getMessage()));
            return List.of();
        }
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        List<String> paths = new ArrayList<>();
        for (WorkspaceManifestEntry entry : rows) {
            if (entry == null || entry.getLogicalPath() == null || entry.getLogicalPath().isBlank()) {
                continue;
            }
            if (!runKind.equalsIgnoreCase(trim(entry.getSourceRunKind()))
                    || !runId.trim().equals(trim(entry.getSourceRunId()))) {
                continue;
            }
            paths.add(entry.getLogicalPath());
        }
        return List.copyOf(paths);
    }

    private static String trim(String text) {
        return text == null ? "" : text.trim();
    }

    /**
     * 日志用短摘要：不把主机路径带出去。
     *
     * @param text 原始消息；可空
     * @return 不超过 200 字的一行
     */
    private static String brief(String text) {
        String safe = text == null ? "" : text.replace('\r', ' ').replace('\n', ' ').trim();
        return safe.length() <= 200 ? safe : safe.substring(0, 200) + "…";
    }
}
