package com.agenthub.runtime.application.workspace;

import com.agenthub.runtime.domain.model.WorkspaceManifestEntry;
import com.agenthub.runtime.domain.repository.WorkspaceManifestRepository;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceRenameAliases;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 已各自更名文件的旧短名落点改写。所属域：runtime 的 application。
 *
 * <p>证据只取会话清单里当前 {@code ACTIVE}、且能按成员显示名反推出「改名前的旧短名」的行：
 * 例如 {@code 周末市集方案-家庭类文案写手.md} 反推回 {@code 周末市集方案.md}，并带着
 * 该行的来源成员键（{@code source_member}）。旧短名重新出现当前行（新一轮产物或采用一份）
 * 时这条证据就不再成立，因此不会被永久锁死。
 *
 * <p>匹配写手只用成员键，不靠显示名字符串：同名显示名但成员键不同的两个人，仍按
 * 「对不上写手」处理，交给新文件 / 冲突的既有规则。同一旧短名对上多份正式文件且无法
 * 用运行编码区分时同样不改写，宁可让用户看到一次冲突，也不猜着把内容写进别人的文件。
 *
 * <p>与 {@code WorkspaceConflictService.resolvedRenames} 共用同一份证据，保证「历史产物行
 * 展示名」与「后续写入落点」口径一致。
 */
@Service
public class WorkspaceRenameAliasResolver implements WorkspaceRenameAliases {

    private final WorkspaceManifestRepository manifests;
    private final WorkspaceMemberNames memberNames;

    /**
     * @param manifests   会话文件清单
     * @param memberNames 成员显示名解析；反推旧短名需要成员显示名，解析不到时按「第N份」规则兜底
     */
    @Autowired
    public WorkspaceRenameAliasResolver(WorkspaceManifestRepository manifests, WorkspaceMemberNames memberNames) {
        this.manifests = manifests;
        this.memberNames = memberNames == null ? WorkspaceMemberNames.NONE : memberNames;
    }

    /**
     * {@inheritDoc}
     *
     * <p>只读查询，每次按当前清单重算：更名、采用一份、新一轮落盘都会立刻反映到下一次写入。
     */
    @Override
    public Landing landing(String sessionKey, String runCode, String memberKey, String logicalPath) {
        String member = trim(memberKey);
        String pathKey = nameKey(logicalPath);
        if (isBlank(sessionKey) || member.isEmpty() || pathKey.isEmpty()) {
            return null;
        }
        List<WorkspaceConflictService.ResolvedRename> all = renames(sessionKey);
        // 已经在写自己的正式文件：原样认下来，交给上交按同一条登记覆盖（追加 / 重写都算）
        for (WorkspaceConflictService.ResolvedRename rename : all) {
            if (rename.entryId() == null || !member.equals(trim(rename.memberKey()))) {
                continue;
            }
            if (pathKey.equals(nameKey(rename.toPath()))) {
                return new Landing(rename.toPath(), rename.entryId());
            }
        }
        // 仍写已被腾空的旧短名：按成员键改到他那份正式文件
        List<WorkspaceConflictService.ResolvedRename> matched = all.stream()
                .filter(rename -> pathKey.equals(nameKey(rename.fromPath())))
                .filter(rename -> member.equals(trim(rename.memberKey())))
                .filter(rename -> rename.entryId() != null)
                .toList();
        if (matched.isEmpty()) {
            return null;
        }
        // 同一次运行最精确；其次是同一旧短名 + 同一成员键只有唯一一份正式文件
        String run = trim(runCode);
        List<WorkspaceConflictService.ResolvedRename> sameRun = matched.stream()
                .filter(rename -> run.equals(trim(rename.runCode())))
                .toList();
        if (sameRun.size() == 1) {
            return new Landing(sameRun.get(0).toPath(), sameRun.get(0).entryId());
        }
        if (sameRun.isEmpty() && matched.size() == 1) {
            return new Landing(matched.get(0).toPath(), matched.get(0).entryId());
        }
        // 对上不止一份正式文件又无法用运行编码区分：不猜，按新文件 / 冲突既有规则处理
        return null;
    }

    /**
     * 本会话全部「已各自更名」的证据：旧短名 → 该成员那份正式文件。
     *
     * <p>只列当前 ACTIVE 的行；旧短名只要还有当前行（ACTIVE 或新一波的 CONFLICT）就不算腾空，
     * 这条证据立刻失效，避免把新一轮产物刷新成上一轮的正式名。
     *
     * @param sessionKey 归一化会话键
     * @return 更名证据；没有时为空表
     */
    public List<WorkspaceConflictService.ResolvedRename> renames(String sessionKey) {
        if (isBlank(sessionKey)) {
            return List.of();
        }
        List<WorkspaceManifestEntry> current = manifests.currentBySession(sessionKey);
        if (current.isEmpty()) {
            return List.of();
        }
        Set<String> currentKeys = new HashSet<>();
        for (WorkspaceManifestEntry entry : current) {
            currentKeys.add(nameKey(entry.getLogicalPath()));
        }
        List<WorkspaceConflictService.ResolvedRename> result = new ArrayList<>();
        for (WorkspaceManifestEntry entry : manifests.activeBySession(sessionKey)) {
            // 只有正式路径上的行才是可继续写入的正本；旁路副本不参与落点改写
            if (entry.getStoragePath() != null
                    && !nameKey(entry.getStoragePath()).equals(nameKey(entry.getLogicalPath()))) {
                continue;
            }
            String displayName = memberNames.displayName(entry.getSourceRunKind(), entry.getSourceRunCode(),
                    entry.getSourceMember());
            String original = WorkspaceConflictService.originalLogicalPath(entry.getLogicalPath(), displayName);
            // 反推不到原短名，或原短名又被当前行占着：都不是可继续套用的「各自更名」结果
            if (original == null || currentKeys.contains(nameKey(original))) {
                continue;
            }
            result.add(new WorkspaceConflictService.ResolvedRename(original, entry.getLogicalPath(), entry.getId(),
                    entry.getSizeBytes(), displayName, entry.getSourceMember(), entry.getSourceRunCode()));
        }
        return result;
    }

    /**
     * 路径大小写归一：与清单库列的 CI 排序、前端短名匹配同一口径。
     */
    private static String nameKey(String path) {
        return path == null ? "" : path.replace('\\', '/').trim().toLowerCase(Locale.ROOT);
    }

    private static String trim(String raw) {
        return raw == null ? "" : raw.trim();
    }

    private static boolean isBlank(String raw) {
        return raw == null || raw.isBlank();
    }
}
