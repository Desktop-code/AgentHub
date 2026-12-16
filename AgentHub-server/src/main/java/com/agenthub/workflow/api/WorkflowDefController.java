package com.agenthub.workflow.api;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.agenthub.common.api.PageResult;
import com.agenthub.common.api.Result;
import com.agenthub.workflow.api.dto.WorkflowDefCreateReq;
import com.agenthub.workflow.api.dto.WorkflowDefPageReq;
import com.agenthub.workflow.api.dto.WorkflowDefResp;
import com.agenthub.workflow.api.dto.WorkflowDefUpdateReq;
import com.agenthub.workflow.api.dto.WorkflowDraftResp;
import com.agenthub.workflow.api.dto.WorkflowPublishReq;
import com.agenthub.workflow.api.dto.WorkflowReleaseActivateReq;
import com.agenthub.workflow.api.dto.WorkflowReleaseActivateResp;
import com.agenthub.workflow.api.dto.WorkflowReleaseInputSchemaResp;
import com.agenthub.workflow.api.dto.WorkflowReleaseResp;
import com.agenthub.workflow.api.dto.WorkflowValidateResp;
import com.agenthub.workflow.application.config.WorkflowDefAppService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 工作流定义接口。所属域：workflow。
 * <p>控制器零业务：租户、校验、发布版本号都在 {@link WorkflowDefAppService}。
 * <p>路径：{@code /api/workflow/defs}；权限见 {@link WorkflowPermissions}。
 * <p>本刀不提供 run / trial / SSE 接口，避免被误读成引擎已通。
 */
@RestController
@RequestMapping("/api/workflow/defs")
public class WorkflowDefController {

    private final WorkflowDefAppService service;

    /**
     * @param service 工作流用例
     */
    public WorkflowDefController(WorkflowDefAppService service) {
        this.service = service;
    }

    /**
     * 分页查询当前租户的工作流。
     *
     * @param req 分页与筛选
     * @return 一页定义
     */
    @SaCheckPermission(WorkflowPermissions.DEF_VIEW)
    @GetMapping
    public Result<PageResult<WorkflowDefResp>> page(@Valid WorkflowDefPageReq req) {
        return Result.ok(service.page(req));
    }

    /**
     * 新建工作流，并自动建最小合法草稿。
     *
     * @param req 编码 / 名称 / 说明
     * @return 新定义
     */
    @SaCheckPermission(WorkflowPermissions.DEF_EDIT)
    @PostMapping
    public Result<WorkflowDefResp> create(@Valid @RequestBody WorkflowDefCreateReq req) {
        return Result.ok(service.create(req));
    }

    /**
     * @param id 主键
     * @return 定义详情
     */
    @SaCheckPermission(WorkflowPermissions.DEF_VIEW)
    @GetMapping("/{id:\\d+}")
    public Result<WorkflowDefResp> get(@PathVariable Long id) {
        return Result.ok(service.get(id));
    }

    /**
     * 改名称与说明；code 不可改。
     *
     * @param id  主键
     * @param req 新名称 / 说明
     * @return 更新后的定义
     */
    @SaCheckPermission(WorkflowPermissions.DEF_EDIT)
    @PutMapping("/{id:\\d+}")
    public Result<WorkflowDefResp> update(@PathVariable Long id,
                                          @Valid @RequestBody WorkflowDefUpdateReq req) {
        return Result.ok(service.update(id, req));
    }

    /**
     * 逻辑删除定义；历史版本与运行记录保留，删除后应用触发失效。
     *
     * @param id 主键
     * @return 空
     */
    @SaCheckPermission(WorkflowPermissions.DEF_EDIT)
    @DeleteMapping("/{id:\\d+}")
    public Result<Void> delete(@PathVariable Long id) {
        service.delete(id);
        return Result.ok(null);
    }

    /**
     * @param id 主键
     * @return 草稿图 + 更新时间
     */
    @SaCheckPermission(WorkflowPermissions.DEF_VIEW)
    @GetMapping("/{id:\\d+}/draft")
    public Result<WorkflowDraftResp> getDraft(@PathVariable Long id) {
        return Result.ok(service.getDraft(id));
    }

    /**
     * 保存草稿。请求体就是 graph_json 对象（nodes / edges / viewport）。
     *
     * @param id                 主键
     * @param graph              图 JSON
     * @param expectedUpdateTime 可选，期望更新时间；不一致返回 409
     * @return 保存后的草稿
     */
    @SaCheckPermission(WorkflowPermissions.DEF_EDIT)
    @PutMapping("/{id:\\d+}/draft")
    public Result<WorkflowDraftResp> saveDraft(@PathVariable Long id,
                                               @RequestBody JsonNode graph,
                                               @RequestParam(required = false) String expectedUpdateTime) {
        return Result.ok(service.saveDraft(id, graph, expectedUpdateTime));
    }

    /**
     * 校验图。请求体为空时检查已保存的草稿；带 graph_json 时检查画布此刻的编排，不落库。
     * <p>规则与发布前检查相同。
     *
     * @param id    主键
     * @param graph 可选，画布此刻的图
     * @return errors / warns / passed
     */
    @SaCheckPermission(WorkflowPermissions.DEF_VIEW)
    @PostMapping("/{id:\\d+}/validate")
    public Result<WorkflowValidateResp> validate(@PathVariable Long id,
                                                @RequestBody(required = false) JsonNode graph) {
        if (graph != null && !graph.isNull() && graph.isObject() && graph.size() > 0) {
            return Result.ok(service.validateGraph(id, graph));
        }
        return Result.ok(service.validate(id));
    }

    /**
     * 发布当前草稿，生成不可变 release。
     *
     * @param id  主键
     * @param req 发布说明，可空
     * @return 新版本
     */
    @SaCheckPermission(WorkflowPermissions.DEF_PUBLISH)
    @PostMapping("/{id:\\d+}/publish")
    public Result<WorkflowReleaseResp> publish(@PathVariable Long id,
                                               @Valid @RequestBody(required = false) WorkflowPublishReq req) {
        return Result.ok(service.publish(id, req));
    }

    /**
     * @param id 主键
     * @return 版本列表，按版本号倒序
     */
    @SaCheckPermission(WorkflowPermissions.DEF_VIEW)
    @GetMapping("/{id:\\d+}/releases")
    public Result<List<WorkflowReleaseResp>> releases(@PathVariable Long id) {
        return Result.ok(service.releases(id));
    }

    /**
     * 取某个已发布版本的 START 入参声明，供画布 SUBGRAPH 节点按钉死版本出槽。
     * <p>只返回声明与必填键，不返回整份图。
     *
     * @param id        工作流定义 id
     * @param releaseId 发布版本 id
     * @return 版本号、声明、必填键
     */
    @SaCheckPermission(WorkflowPermissions.DEF_VIEW)
    @GetMapping("/{id:\\d+}/releases/{releaseId:\\d+}/input-schema")
    public Result<WorkflowReleaseInputSchemaResp> releaseInputSchema(@PathVariable Long id,
                                                                     @PathVariable Long releaseId) {
        return Result.ok(service.releaseInputSchema(id, releaseId));
    }

    /**
     * 把草稿恢复成该已发布版本，并把默认发布指针指回去。
     * <p>不新增版本。权限与发布相同，因为会改线上默认。
     *
     * @param id        工作流定义 id
     * @param releaseId 目标版本
     * @param req       overwrite 表示用户已确认覆盖未发布改动
     * @return 版本元数据与该版的图
     */
    @SaCheckPermission(WorkflowPermissions.DEF_PUBLISH)
    @PostMapping("/{id:\\d+}/releases/{releaseId:\\d+}/activate")
    public Result<WorkflowReleaseActivateResp> activate(@PathVariable Long id,
                                                       @PathVariable Long releaseId,
                                                       @RequestBody(required = false) WorkflowReleaseActivateReq req) {
        return Result.ok(service.activate(id, releaseId, req));
    }
}
