package com.agenthub.eval.infra;

import com.agenthub.eval.domain.model.EvalArtifact;
import com.agenthub.runtime.domain.model.WorkspaceManifestEntry;
import com.agenthub.runtime.domain.repository.WorkspaceManifestRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 从这次评测会话的工作区文件清单读取留下的产物文件。所属域：eval 的 infra。
 * <p>只读 {@code trial-{sessionId}} 下当前有效行，不读文件正文、不改清单。
 * 清单缺失或读取失败时文件列表留空，禁止编造文件名。
 */
@Slf4j
@Component
public class EvalWorkspaceFileReader {

    private final WorkspaceManifestRepository manifests;

    /**
     * @param manifests 会话文件清单，只读
     */
    public EvalWorkspaceFileReader(WorkspaceManifestRepository manifests) {
        this.manifests = manifests;
    }

    /**
     * 按评测会话回填留下的产物文件。
     *
     * @param artifact  产物，非空
     * @param sessionId 评测会话 id
     */
    public void fill(EvalArtifact artifact, String sessionId) {
        if (artifact == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        try {
            artifact.setFiles(readFiles("trial-" + sessionId.trim()));
        } catch (RuntimeException ex) {
            log.warn("评测读取工作区产物失败 session={}：{}", sessionId, ex.getMessage());
            artifact.setFiles(new ArrayList<>());
        }
    }

    /**
     * 按工作流运行回填留下的产物文件。试跑没有工作台会话时，目录键是 trial-{runId}。
     *
     * @param artifact      产物
     * @param workflowRunId 工作流运行主键
     */
    public void fillByWorkflowRun(EvalArtifact artifact, Long workflowRunId) {
        if (artifact == null || workflowRunId == null) {
            return;
        }
        try {
            artifact.setFiles(readFiles("trial-" + workflowRunId));
        } catch (RuntimeException ex) {
            log.warn("评测读取工作流产物文件失败 run={}：{}", workflowRunId, ex.getMessage());
            artifact.setFiles(new ArrayList<>());
        }
    }

    /**
     * 把清单行收成评测文件摘要。单测可直接喂内存行。
     *
     * @param sessionKey 归一化会话键
     * @return 当前有效文件；没有时为空表
     */
    List<EvalArtifact.FileSummary> readFiles(String sessionKey) {
        List<WorkspaceManifestEntry> rows = manifests.activeBySession(sessionKey);
        List<EvalArtifact.FileSummary> list = new ArrayList<>();
        if (rows == null) {
            return list;
        }
        for (WorkspaceManifestEntry entry : rows) {
            if (entry == null || entry.getLogicalPath() == null || entry.getLogicalPath().isBlank()) {
                continue;
            }
            EvalArtifact.FileSummary one = new EvalArtifact.FileSummary();
            String path = entry.getLogicalPath().trim().replace('\\', '/');
            one.setPath(path);
            one.setName(baseName(path));
            one.setType(extensionOf(one.getName()));
            list.add(one);
        }
        return list;
    }

    private static String baseName(String path) {
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return slash >= 0 && slash < path.length() - 1 ? path.substring(slash + 1) : path;
    }

    private static String extensionOf(String name) {
        if (name == null) {
            return null;
        }
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) {
            return null;
        }
        return name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
