package com.agenthub.runtime.application.workspace;

import com.agenthub.common.error.BizException;
import com.agenthub.common.error.ErrorCode;
import com.agenthub.runtime.api.dto.WorkspaceConflictReceiptResp;
import com.agenthub.runtime.api.dto.WorkspaceConflictRenameResp;
import com.agenthub.runtime.api.dto.WorkspaceConflictResp;
import com.agenthub.runtime.application.TrialAccess;
import com.agenthub.runtime.application.TrialEventWriter;
import com.agenthub.runtime.domain.model.EventType;
import com.agenthub.runtime.domain.model.WorkspaceRunKind;
import com.agenthub.runtime.domain.repository.RunEventRepository;
import com.agenthub.runtime.domain.repository.RunSessionRepository;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 冲突列表与用户指定正本的入口编排。所属域：runtime 的 application。
 *
 * <p>会话归属先由 {@link TrialAccess#requireWorkspace(Long)} 校验，再交给
 * {@link WorkspaceConflictService}；这里只做 DTO 映射与候选下载地址拼装，
 * 不拼任何宿主路径，也不新开冲突中心页。
 *
 * <p>选完之后除了返回回执，还把同一份结构追加成 {@code workspace_conflict} 会话事件：
 * 冲突选项卡要与成员选项卡一样能从会话正本重建，刷新 / 回放时才能把回执留在
 * 作出选择的那一轮，并把当轮改名后的正式名一起画回来。
 */
@Service
public class WorkspaceConflictAppService {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceConflictAppService.class);

    private final TrialAccess access;
    private final WorkspaceConflictService conflicts;
    private final RunSessionRepository sessions;
    private final RunEventRepository events;
    private final TrialEventWriter eventWriter;
    private final ObjectMapper json;

    /**
     * @param access      会话 / 调试运行归属校验
     * @param conflicts   冲突裁决服务
     * @param sessions    会话仓储：只有真实会话才有会话正本可写，画布调试运行没有
     * @param events      事件仓储，取会话内下一个序号
     * @param eventWriter 事件写入（统一脱敏与正文上限）
     * @param json        全站 ObjectMapper，序列化回执正文
     */
    public WorkspaceConflictAppService(TrialAccess access, WorkspaceConflictService conflicts,
                                       RunSessionRepository sessions, RunEventRepository events,
                                       TrialEventWriter eventWriter, ObjectMapper json) {
        this.access = access;
        this.conflicts = conflicts;
        this.sessions = sessions;
        this.events = events;
        this.eventWriter = eventWriter;
        this.json = json;
    }

    /**
     * 列出某会话当前未解除的冲突组。
     *
     * @param sessionId 工作台会话主键，或画布调试的运行主键
     * @return 冲突组；没有时为空表
     */
    public List<WorkspaceConflictResp> list(Long sessionId) {
        access.requireWorkspace(sessionId);
        String sessionKey = sessionKeyOf(sessionId);
        return conflicts.conflicts(sessionKey).stream().map(group -> {
            WorkspaceConflictResp resp = new WorkspaceConflictResp();
            resp.setLogicalPath(group.logicalPath());
            resp.setCandidates(group.candidates().stream().map(candidate -> {
                WorkspaceConflictResp.Candidate item = new WorkspaceConflictResp.Candidate();
                item.setId(candidate.id());
                item.setFileName(candidate.fileName());
                item.setSize(candidate.size());
                item.setSourceLabel(candidate.sourceLabel());
                item.setHashBrief(candidate.hashBrief());
                item.setDisplayName(candidate.displayName());
                item.setKeepBothName(candidate.keepBothName());
                // 候选下载走清单主键，旁路存储名只留在服务端；仍复用已鉴权的下载接口
                item.setDownloadUrl("/api/runtime/workspace/download?sessionId=" + sessionId
                        + "&entryId=" + candidate.id());
                return item;
            }).toList());
            return resp;
        }).toList();
    }

    /**
     * 列出本会话已按「两份都保留，分别改名」落盘的文件映射。
     *
     * <p>历史产物行落的是改名前的短名；前端用这份映射把展示名刷新成正式名，
     * 同时保留按清单主键下载，不再两个按钮都下到正式短名上的同一份。
     *
     * @param sessionId 工作台会话主键，或画布调试的运行主键
     * @return 旧短名 → 新正式名；没有时为空表
     */
    public List<WorkspaceConflictRenameResp> renames(Long sessionId) {
        access.requireWorkspace(sessionId);
        String sessionKey = sessionKeyOf(sessionId);
        return conflicts.resolvedRenames(sessionKey).stream().map(rename -> {
            WorkspaceConflictRenameResp resp = new WorkspaceConflictRenameResp();
            resp.setFromPath(rename.fromPath());
            resp.setToPath(rename.toPath());
            resp.setEntryId(rename.entryId());
            resp.setSize(rename.size());
            resp.setDisplayName(rename.displayName());
            // 仍复用已鉴权的下载接口；清单主键在服务端解析当前存储位置
            resp.setDownloadUrl("/api/runtime/workspace/download?sessionId=" + sessionId
                    + "&entryId=" + rename.entryId());
            return resp;
        }).toList();
    }

    /**
     * 解除同名冲突：指定一份正本，或两份都保留、分别改名。
     *
     * <p>动作成功后把「选了哪种方式、回执文案、真正落盘的新文件名」写成一条
     * {@code workspace_conflict} 事件。事件追加在本轮时间线末尾，回放时因此留在
     * 作出选择的那一轮；调用方拿同一份回执即时收起选项卡，不必再靠页面内存。
     *
     * @param sessionId   工作台会话主键，或画布调试的运行主键
     * @param logicalPath 冲突组展示路径
     * @param candidateId 指定正本时的清单主键；分别改名时可为空
     * @param mode        解除方式；空按 {@code ADOPT} 处理
     * @return 选完的回执；冲突已不存在时沿用领域服务的业务异常口径
     */
    public WorkspaceConflictReceiptResp resolve(Long sessionId, String logicalPath, Long candidateId, String mode) {
        access.requireWorkspace(sessionId);
        String sessionKey = sessionKeyOf(sessionId);
        WorkspaceScope scope = WorkspaceScope.root(sessionKey, sessionKey, WorkspaceRunKind.AGENT, "",
                String.valueOf(sessionId));
        boolean keepBoth = "KEEP_BOTH".equalsIgnoreCase(mode == null ? "" : mode.trim());
        // 先留一份冲突组快照：解除后组就从列表消失，但签名、候选主键、显示名还要用来拼回执
        WorkspaceConflictService.ConflictGroup group = findGroup(conflicts.conflicts(sessionKey), logicalPath);
        if (keepBoth) {
            conflicts.resolveKeepBoth(scope, logicalPath);
        } else {
            if (candidateId == null) {
                throw new BizException(ErrorCode.BAD_REQUEST, "请选择要作为正本的文件。");
            }
            conflicts.resolveSelection(scope, logicalPath, candidateId);
        }
        // 组本来就不在（被并发解除且领域服务未拦截）：不编造签名，也不写回执
        if (group == null) {
            return null;
        }
        WorkspaceConflictReceiptResp receipt = receiptOf(sessionKey, group, keepBoth, candidateId);
        appendReceiptEvent(sessionId, receipt);
        return receipt;
    }

    /**
     * 按冲突组快照拼回执：动作、签名、一句人话与真实落盘的新名。
     *
     * @param sessionKey  归一化会话键
     * @param group       解除前的冲突组
     * @param keepBoth    true 表示「两份都保留，分别改名」
     * @param candidateId 采用一份时的清单主键
     * @return 回执视图
     */
    private WorkspaceConflictReceiptResp receiptOf(String sessionKey,
            WorkspaceConflictService.ConflictGroup group, boolean keepBoth, Long candidateId) {
        WorkspaceConflictReceiptResp receipt = new WorkspaceConflictReceiptResp();
        receipt.setLogicalPath(group.logicalPath());
        receipt.setSignature(signatureOf(group));
        receipt.setAction(keepBoth ? "KEEP_BOTH" : "ADOPT");
        if (keepBoth) {
            // 只认这一组自己的清单主键：同一路径更早一轮的改名不能被当成这次的结果
            Set<Long> groupIds = group.candidates().stream()
                    .map(WorkspaceConflictService.Candidate::id)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());
            List<WorkspaceConflictService.ResolvedRename> resolved = conflicts.resolvedRenames(sessionKey).stream()
                    .filter(rename -> groupIds.contains(rename.entryId()))
                    .toList();
            List<WorkspaceConflictReceiptResp.Rename> renames = new ArrayList<>();
            // 顺序跟冲突组一致：回执里先家庭、再招商，与选项卡上的 A / B 对得上
            for (WorkspaceConflictService.Candidate candidate : group.candidates()) {
                resolved.stream()
                        .filter(rename -> Objects.equals(rename.entryId(), candidate.id()))
                        .findFirst()
                        .ifPresent(rename -> renames.add(renameOf(rename)));
            }
            receipt.setRenames(renames);
            String names = renames.stream()
                    .map(WorkspaceConflictReceiptResp.Rename::getToPath)
                    .filter(name -> name != null && !name.isBlank())
                    .collect(Collectors.joining(" 和 "));
            // 新名以真正落盘的为准：撞名追加版本号时，点击前预演的名字会与磁盘不一致
            receipt.setReceipt(names.isBlank()
                    ? "两份都保留，已分别改名"
                    : "两份都保留，已分别改名为 " + names);
            return receipt;
        }
        WorkspaceConflictService.Candidate chosen = group.candidates().stream()
                .filter(candidate -> Objects.equals(candidate.id(), candidateId))
                .findFirst()
                .orElse(null);
        String label = chosen == null ? "" : displayNameOf(chosen);
        receipt.setReceipt(label.isBlank()
                ? "已采用所选这份作为正本，冲突标记已解除"
                : "已采用「" + label + "」这份作为正本，冲突标记已解除");
        return receipt;
    }

    /**
     * 把回执追加进会话正本（{@code agent_run_event}）。
     *
     * <p>只有真实会话才有正本；画布调试的「会话主键」其实是运行主键，不写事件。
     * 写入失败不回滚已经解除的冲突：冲突裁决是业务终态，回执落库是副作用，
     * 失败只记日志，不让用户以为「文件没处理成功」。
     *
     * @param sessionId 会话主键
     * @param receipt   已拼好的回执
     */
    private void appendReceiptEvent(Long sessionId, WorkspaceConflictReceiptResp receipt) {
        if (sessionId == null || sessions.findById(sessionId).isEmpty()) {
            return;
        }
        try {
            String body = json.writeValueAsString(receipt);
            int seq = events.nextSeq(sessionId);
            eventWriter.append(sessionId, seq, EventType.WORKSPACE_CONFLICT,
                    receipt.getReceipt(), body, null, null);
        } catch (Exception ex) {
            // 不写正文、不写文件路径以外的内部信息：只记会话与冲突路径便于排查
            log.warn("[Agent][workspace] 冲突回执写会话正本失败 session={} path={} cause={}",
                    sessionId, receipt.getLogicalPath(), ex.getClass().getSimpleName());
        }
    }

    /**
     * 在冲突组列表里按逻辑路径找这一组；请求路径来自选项卡自己的展示路径。
     *
     * @param groups      解除前的冲突组
     * @param logicalPath 冲突组展示路径
     * @return 命中的组；没有时 null
     */
    private static WorkspaceConflictService.ConflictGroup findGroup(
            List<WorkspaceConflictService.ConflictGroup> groups, String logicalPath) {
        String target = nameKey(logicalPath);
        if (target.isEmpty()) {
            return null;
        }
        return groups.stream().filter(group -> target.equals(nameKey(group.logicalPath()))).findFirst().orElse(null);
    }

    /**
     * 冲突组签名：与前端 {@code conflictSignatureOf} 同口径，回执按它区分同一路径的多轮冲突。
     *
     * @param group 冲突组
     * @return 小写路径 + {@code #} + 升序候选主键
     */
    private static String signatureOf(WorkspaceConflictService.ConflictGroup group) {
        String path = nameKey(group.logicalPath());
        String ids = group.candidates().stream()
                .map(WorkspaceConflictService.Candidate::id)
                .filter(Objects::nonNull)
                .sorted()
                .map(String::valueOf)
                .collect(Collectors.joining(","));
        return path + "#" + ids;
    }

    /**
     * 选项卡上怎么称呼这一份：优先成员显示名；解析不到时退回不含内部编码的中性来源。
     *
     * @param candidate 冲突候选
     * @return 可展示称呼
     */
    private static String displayNameOf(WorkspaceConflictService.Candidate candidate) {
        String name = candidate.displayName() == null ? "" : candidate.displayName().trim();
        if (!name.isEmpty()) {
            return name;
        }
        String label = candidate.sourceLabel() == null ? "" : candidate.sourceLabel().trim();
        return label.isEmpty() ? "另一份同名文件" : label;
    }

    /**
     * 领域里的改名结果 → 回执里的改名项。
     *
     * @param rename 改名结果
     * @return DTO
     */
    private static WorkspaceConflictReceiptResp.Rename renameOf(WorkspaceConflictService.ResolvedRename rename) {
        WorkspaceConflictReceiptResp.Rename item = new WorkspaceConflictReceiptResp.Rename();
        item.setFromPath(rename.fromPath());
        item.setToPath(rename.toPath());
        item.setEntryId(rename.entryId());
        item.setSize(rename.size());
        item.setDisplayName(rename.displayName());
        return item;
    }

    /**
     * 路径大小写归一：与清单列、前端短名匹配同一口径。
     *
     * @param path 逻辑路径，可空
     * @return 小写正斜杠路径；空输入为空串
     */
    private static String nameKey(String path) {
        return path == null ? "" : path.replace('\\', '/').trim().toLowerCase(Locale.ROOT);
    }

    /**
     * 所有工作区沙箱的会话长期根都按 {@code trial-<主键>} 命名；
     * 画布调试也复用同一个根，因此这里不区分会话 / 运行。
     */
    private static String sessionKeyOf(Long sessionId) {
        return "trial-" + sessionId;
    }
}
