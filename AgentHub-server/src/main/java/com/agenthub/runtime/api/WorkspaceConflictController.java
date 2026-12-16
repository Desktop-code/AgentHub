package com.agenthub.runtime.api;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.agenthub.common.api.Result;
import com.agenthub.runtime.api.dto.WorkspaceConflictReceiptResp;
import com.agenthub.runtime.api.dto.WorkspaceConflictRenameResp;
import com.agenthub.runtime.api.dto.WorkspaceConflictResolveReq;
import com.agenthub.runtime.api.dto.WorkspaceConflictResp;
import com.agenthub.runtime.application.workspace.WorkspaceConflictAppService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 工作区同名冲突的轻量入口。所属域：runtime 的 api。
 *
 * <p>不新开冲突管理页：前端把它投影成一张平台冲突选项卡（不是成员提问，也不走停等），
 * 这里只提供列表与「指定正本 / 分别改名」两个动作。鉴权口径与文件下载一致，
 * 仍由 {@code runtime:trial:list} 与会话归属校验共同把关。
 */
@RestController
@RequestMapping("/api/runtime/workspace")
public class WorkspaceConflictController {

    private final WorkspaceConflictAppService conflicts;

    /**
     * @param conflicts 冲突列表与指定正本的编排服务
     */
    public WorkspaceConflictController(WorkspaceConflictAppService conflicts) {
        this.conflicts = conflicts;
    }

    /**
     * 列出某会话当前未解除的冲突。
     *
     * @param sessionId 工作台会话主键，或画布调试的运行主键
     * @return 冲突组；没有时为空数组
     */
    @SaCheckPermission(RuntimePermissions.LIST)
    @GetMapping("/conflicts")
    public Result<List<WorkspaceConflictResp>> list(@RequestParam Long sessionId) {
        return Result.ok(conflicts.list(sessionId));
    }

    /**
     * 列出本会话已按「两份都保留，分别改名」落盘的文件映射。
     *
     * @param sessionId 工作台会话主键，或画布调试的运行主键
     * @return 旧短名 → 新正式名；没有时为空数组
     */
    @SaCheckPermission(RuntimePermissions.LIST)
    @GetMapping("/renames")
    public Result<List<WorkspaceConflictRenameResp>> renames(@RequestParam Long sessionId) {
        return Result.ok(conflicts.renames(sessionId));
    }

    /**
     * 解除同名冲突：指定一份正本，或两份都保留、分别改名。
     *
     * <p>返回的回执同时已追加进会话正本（{@code workspace_conflict} 事件）：
     * 前端用它即时收起选项卡，刷新 / 回放时再从正本重建同一份回执。
     *
     * @param req 会话、逻辑路径、解除方式与候选主键
     * @return 选完的回执；重复点击且冲突已不存在时 data 为 null
     */
    // 指定正本 / 改名都会改清单与正式文件，按「可运行」权限收口，不能只凭只读列表权限
    @SaCheckPermission(RuntimePermissions.RUN)
    @PostMapping("/conflicts/resolve")
    public Result<WorkspaceConflictReceiptResp> resolve(@Valid @RequestBody WorkspaceConflictResolveReq req) {
        return Result.ok(conflicts.resolve(
                req.getSessionId(), req.getLogicalPath(), req.getCandidateId(), req.getMode()));
    }
}
