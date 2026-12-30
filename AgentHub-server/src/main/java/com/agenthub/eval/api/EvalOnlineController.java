package com.agenthub.eval.api;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.agenthub.common.api.PageResult;
import com.agenthub.common.api.Result;
import com.agenthub.eval.api.dto.EvalImportResp;
import com.agenthub.eval.api.dto.EvalOnlinePromoteReq;
import com.agenthub.eval.api.dto.EvalOnlineScorePageReq;
import com.agenthub.eval.api.dto.EvalOnlineScoreResp;
import com.agenthub.eval.api.dto.EvalOnlineSummaryReq;
import com.agenthub.eval.api.dto.EvalOnlineSummaryResp;
import com.agenthub.eval.application.OnlineEvalAppService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 线上打分查看与失败回流。所属域：eval。
 * <p>只查看汇总，不做告警。控制器零业务。
 */
@RestController
@RequestMapping("/api/eval/online")
public class EvalOnlineController {

    private final OnlineEvalAppService online;

    /**
     * @param online 线上打分用例
     */
    public EvalOnlineController(OnlineEvalAppService online) {
        this.online = online;
    }

    /**
     * 分页列出已留下的线上打分。
     *
     * @param req 筛选
     * @return 分页
     */
    @SaCheckPermission(EvalPermissions.RUN_VIEW)
    @GetMapping("/scores")
    public Result<PageResult<EvalOnlineScoreResp>> page(@Valid EvalOnlineScorePageReq req) {
        return Result.ok(online.page(req));
    }

    /**
     * 按天或按周汇总通过情况、失败原因、耗时和调用次数。
     *
     * @param req 粒度与筛选
     * @return 汇总
     */
    @SaCheckPermission(EvalPermissions.RUN_VIEW)
    @GetMapping("/summary")
    public Result<EvalOnlineSummaryResp> summary(@Valid EvalOnlineSummaryReq req) {
        return Result.ok(online.summarize(req));
    }

    /**
     * 把线上失败的一轮留进回归用例。写入后仍是待补断言。
     *
     * @param id  线上打分主键
     * @param req 目标套件
     * @return 升版结果
     */
    @SaCheckPermission(EvalPermissions.SUITE_EDIT)
    @PostMapping("/scores/{id:\\d+}/promote")
    public Result<EvalImportResp> promote(@PathVariable Long id, @Valid @RequestBody EvalOnlinePromoteReq req) {
        return Result.ok(online.promote(id, req));
    }
}
