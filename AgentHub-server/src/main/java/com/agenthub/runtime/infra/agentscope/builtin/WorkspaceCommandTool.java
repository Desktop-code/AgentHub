package com.agenthub.runtime.infra.agentscope.builtin;

import com.agenthub.runtime.domain.service.sandbox.WorkspaceAccessException;
import com.agenthub.runtime.domain.service.sandbox.SandboxCallMarker;
import com.agenthub.runtime.domain.service.sandbox.SandboxCallProbe;
import com.agenthub.runtime.domain.service.sandbox.SandboxMode;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceCommandPolicy;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceErrorTexts;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceExecResult;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 会话工作区命令工具：把「在会话沙箱里跑一条命令」包成对用户可见的内置工具。所属域：runtime 的 infra。
 *
 * <p><b>唯一执行通道是沙箱门面的执行口</b>：本类不出现 Docker、不创建容器、不拼 docker 命令，
 * 也不在平台进程里起子进程。门面 {@link WorkspaceSandboxFacade#exec(String, List, java.time.Duration)}
 * 只把命令交给当前会话的容器执行代理；目录隔离、强制目录、自动降级或容器不可用时由门面明确失败。
 * 这样「命令只在容器内运行」这条边界只有一处实现，工具侧不会另开一条宿主执行路径。
 *
 * <p><b>为什么拒绝而不是降级</b>：文件类工具在目录隔离下仍有意义（同一份会话目录），
 * 命令没有目录版兜底——用平台权限跑模型给的命令会直接破坏隔离，所以这里必须让本次调用可见地失败。
 *
 * <p><b>高危命令拦截</b>：拆好参数后、调用执行口之前，再过一遍 {@link WorkspaceCommandPolicy}。
 * 该策略只看参数列表里的程序入口（含包装器与 busybox applet 展开），壳、破坏性删除、格式化、
 * 关机、提权与逃逸类程序一律拒绝；被拦时命令不进入 {@code docker exec}，工作区一个字节都不动。
 * 名单是固定在代码里的平台口径，不是可关闭配置；解释器脚本正文不做静态审查（残余风险）。
 *
 * <p><b>命名</b>：不叫 bash / shell / 终端，因为它是「执行一条命令」而不是交互式会话；
 * 也不以 {@code workspace} 前缀开头，因为 {@code ToolResultOffloadPolicy} 把该前缀视为
 * 「结果已在工具侧按读取窗口限长」的文件工具，命令输出须继续走通用的回灌截断与超长落盘。
 *
 * <p>线程安全：无状态；同一容器内的并发由执行代理自己串行处理，本类不缓存中间结果。
 */
@Component
public class WorkspaceCommandTool {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceCommandTool.class);

    /** 调用名，须与 tool_item.name 一致（装配期按此名找实现） */
    public static final String TOOL_NAME = "runWorkspaceCommand";

    /** 面向模型的说明；工具管理里的备注必须是同一句 */
    public static final String DESCRIPTION =
            "在当前会话的沙箱容器内执行一条命令，返回退出码、标准输出与标准错误；工作目录固定为 /workspace，"
                    + "产物写到工作区文件里。命令按参数直接执行，不经过 shell（管道、重定向、通配符不生效），"
                    + "只允许工作区内的路径。仅在容器可用时于容器内运行；目录隔离或降级时拒绝执行，"
                    + "不会在目录隔离或平台进程里跑命令。破坏性删除、格式化、关机、提权、shell 与包装绕过等"
                    + "高危命令会被直接拒绝；不审查解释器脚本正文。";

    /** 单条命令文本上限：只防把整段脚本塞进出口参数，不承担截断职责 */
    private static final int MAX_COMMAND_CHARS = 4096;

    /**
     * 不经过 shell 时不会生效的字符（引号外出现即拒绝）。
     * <p>
     * 为什么直接拒绝而不是原样交给命令：{@code ls | head} 会被拆成 {@code ["ls","|","head"]}，
     * 命令报错但模型很可能误以为「管道跑了、只是没输出」。明确说清「不经过 shell」比让模型猜便宜得多。
     */
    private static final String SHELL_ONLY_CHARS = "|&;<>`$()*?";

    /** 工作区在容器内的固定挂载路径（与门面虚拟前缀一致） */
    private static final String WORKSPACE_ROOT = "/workspace";

    /** 所有执行都经这门面；它内部再决定容器 / 目录后端并统一拒绝口径 */
    private final WorkspaceSandboxFacade facade;

    /**
     * @param facade 会话工作区沙箱门面
     */
    @Autowired
    public WorkspaceCommandTool(WorkspaceSandboxFacade facade) {
        this.facade = facade;
    }

    /**
     * 在当前会话的沙箱容器内执行一条命令。
     *
     * @param command        命令文本，按空白分参数、支持单双引号；不以 /workspace 开头的绝对路径与 .. 会被拒绝
     * @param runtimeContext 引擎注入的会话上下文，只用于取 sessionId，不进 JSON Schema
     * @return 给模型看的执行回执（退出码 / 标准输出 / 标准错误）；失败时以「执行失败：」开头，不抛给引擎
     */
    @Tool(
            name = TOOL_NAME,
            description = DESCRIPTION,
            readOnly = false,
            concurrencySafe = false)
    public String run(
            @ToolParam(
                    name = "command",
                    description = "要执行的命令，按空格分参数、可用引号，例如 ls -la 或 python3 main.py；"
                            + "不支持管道、重定向与通配符（不经过 shell）") String command,
            RuntimeContext runtimeContext
    ) {
        // 先做纯参数校验：不碰门面、不碰容器，非法输入绝不下沉到任何执行环境
        List<String> argv;
        try {
            argv = parse(command);
        } catch (IllegalArgumentException rejected) {
            return "执行失败：" + WorkspaceErrorTexts.scrub(rejected.getMessage());
        }
        if (argv.isEmpty()) {
            return "执行失败：command 不能为空。";
        }

        String rawSessionId = sessionId(runtimeContext);
        // 探针只读模式、不改后端：前后都是容器才给本次回执打【容器】
        SandboxCallProbe probe = beginProbe(rawSessionId);
        // 只读判断本会话是否已经固定目录；强制目录也不探活。
        // 未落定的自动模式会话不在这里预判，交给门面在参数校验通过后懒启动探活。
        SandboxMode explicitMode = sessionModeOf(rawSessionId);
        if (explicitMode == SandboxMode.DIRECTORY
                || (explicitMode == null && facade.configuredDirectory())) {
            // 目录隔离 / 强制目录 / 已降级：入口就失败，连 docker exec 都不尝试
            return notContainerFailure(SandboxMode.DIRECTORY.label(), null);
        }
        // 高危命令拦截：必须在任何执行口调用之前完成，被拦时命令未执行、工作区不被这条调用改动
        WorkspaceCommandPolicy.Rejection banned = WorkspaceCommandPolicy.screen(argv);
        if (banned != null) {
            log.warn("[Agent][{}] 拒绝高危命令 program={} reason={}",
                    TOOL_NAME, banned.program(), banned.reason());
            return "执行失败：该命令被禁止执行：" + banned.program() + "（" + banned.reason() + "），命令未执行。";
        }
        // 路径校验：拦截看程序入口，路径看参数，两者都在执行前完成
        try {
            rejectOutsideWorkspace(argv);
        } catch (IllegalArgumentException rejected) {
            return "执行失败：" + WorkspaceErrorTexts.scrub(rejected.getMessage());
        }
        try {
            // 时限传 null：沿用执行口自带的默认时限，本刀不新增超时配置
            WorkspaceExecResult result = facade.exec(rawSessionId, argv, null);
            String text = render(result);
            return SandboxCallMarker.markIfContainer(text, probe != null && probe.usedContainer());
        } catch (WorkspaceAccessException rejected) {
            // 强制容器探测失败、运行中降级、执行代理异常都走这里：可见失败，绝不回落到宿主进程
            log.warn("[Agent][{}] 沙箱执行被拒绝 err={}", TOOL_NAME, brief(rejected.getMessage()));
            return notContainerFailure(unavailableLabel(), WorkspaceErrorTexts.scrub(rejected.getMessage()));
        } catch (RuntimeException ex) {
            // 异常可能含本机路径或 docker 输出，只进日志；模型侧给可行动的一句话
            log.warn("[Agent][{}] 执行异常 err={}", TOOL_NAME, WorkspaceErrorTexts.scrub(ex.getMessage()));
            return "执行失败：沙箱执行异常，命令未执行。请稍后重试。";
        }
    }

    /**
     * 把命令文本切成参数数组（不经过 shell）。
     *
     * <p>规则：空白分参数；单引号内按字面保留；双引号内支持空格；反斜杠转义下一个字符。
     * 引号外出现管道 / 重定向 / 通配符 / 变量展开字符时直接拒绝，并提示加引号或拆命令。
     *
     * <p>本方法只负责「切分」：高危程序名单与工作区路径校验都在 {@code run} 里按顺序执行，
     * 保证「子命令判定」先于「参数路径判定」，且两者都在任何执行口调用之前。
     *
     * <p>公开仅为让单测直接校验切分规则；运行时只由本类 {@code run} 调用。
     *
     * @param command 命令文本，可空
     * @return 参数数组；空文本返回空列表
     * @throws IllegalArgumentException 命令过长、引号未闭合或含 shell 专有语法
     */
    public static List<String> parse(String command) {
        if (command == null || command.isBlank()) {
            return List.of();
        }
        String text = command.trim();
        if (text.length() > MAX_COMMAND_CHARS) {
            throw new IllegalArgumentException("命令过长（超过 " + MAX_COMMAND_CHARS + " 字符），请精简或先写成工作区里的脚本文件。");
        }
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        // 记录「这个参数已经出现过」：空引号 "" 也要算一个参数
        boolean tokenStarted = false;
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            // 单引号内一切按字面；双引号外与内都允许反斜杠转义
            if (c == '\\' && !inSingle && i + 1 < text.length()) {
                current.append(text.charAt(++i));
                tokenStarted = true;
                continue;
            }
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
                tokenStarted = true;
                continue;
            }
            if (c == '"' && !inSingle) {
                inDouble = !inDouble;
                tokenStarted = true;
                continue;
            }
            if (!inSingle && !inDouble) {
                if (Character.isWhitespace(c)) {
                    if (tokenStarted) {
                        tokens.add(current.toString());
                        current.setLength(0);
                        tokenStarted = false;
                    }
                    continue;
                }
                if (SHELL_ONLY_CHARS.indexOf(c) >= 0) {
                    throw new IllegalArgumentException("命令按参数直接执行，不经过 shell：" + c
                            + " 这类管道 / 重定向 / 通配符语法不会生效，请加引号或拆成单条命令。");
                }
            }
            current.append(c);
            tokenStarted = true;
        }
        if (inSingle || inDouble) {
            throw new IllegalArgumentException("命令里的引号没有成对闭合。");
        }
        if (tokenStarted) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    /**
     * 拒绝越出会话工作区的路径参数。
     *
     * <p>容器里只有 {@code /workspace} 挂的是本会话工作区，其余路径属于镜像的只读根。
     * 本工具对外口径是「工作区命令」，因此不给 {@code ..} 与工作区外的绝对路径留口子，
     * 免得模型把镜像内部路径当成本会话产物。
     *
     * @param tokens 已切分的参数
     * @throws IllegalArgumentException 出现 .. 越界或工作区外的绝对路径
     */
    private static void rejectOutsideWorkspace(List<String> tokens) {
        for (String token : tokens) {
            String normalized = token.replace('\\', '/');
            // 绝对路径只允许 /workspace 本身或其子路径
            if (normalized.startsWith("/")
                    && !WORKSPACE_ROOT.equals(normalized)
                    && !normalized.startsWith(WORKSPACE_ROOT + "/")) {
                throw new IllegalArgumentException("只允许 /workspace 下的路径，不能访问工作区之外：" + token);
            }
            // .. 出现在任何一段都视为越界，避免 a/../../b 这类绕行
            if ("..".equals(normalized) || normalized.startsWith("../")
                    || normalized.contains("/../") || normalized.endsWith("/..")) {
                throw new IllegalArgumentException("不能用 .. 越出会话工作区：" + token);
            }
        }
    }

    /**
     * 渲染成功回执：退出码、标准输出、标准错误都要给模型看到。
     *
     * <p>非 0 退出码不算工具失败：命令确实跑了，模型需要自己判断并决定下一步；
     * 只有「没在容器里跑」才是失败。
     *
     * @param result 门面返回的执行结果
     * @return 回执正文
     */
    private static String render(WorkspaceExecResult result) {
        StringBuilder body = new StringBuilder();
        body.append("命令已在会话沙箱容器内执行（工作目录 ").append(WORKSPACE_ROOT).append("）。\n");
        body.append("退出码：").append(result.exitCode()).append('\n');
        if (result.timedOut()) {
            body.append("执行超时：超过单次执行时限已被终止，请缩小读取 / 处理范围后重跑。\n");
        }
        body.append("标准输出：\n").append(orNone(result.stdoutText())).append('\n');
        body.append("标准错误：\n").append(orNone(result.stderrText()));
        return body.toString();
    }

    /**
     * 统一的「不是容器隔离」失败文案。
     *
     * @param label  当前实际形态的短标签，如「目录隔离」「沙箱不可用」
     * @param detail 门面给出的具体原因，可空
     * @return 说明「命令未执行」的失败正文
     */
    private static String notContainerFailure(String label, String detail) {
        StringBuilder text = new StringBuilder("执行失败：当前不是容器隔离（").append(label).append("），命令未执行。");
        text.append("命令只在会话沙箱容器内运行，不会改在目录隔离或平台进程中执行；");
        text.append("需要执行请确保 Docker 沙箱就绪后重试。");
        if (detail != null && !detail.isBlank()) {
            text.append("\n原因：").append(detail);
        }
        return text.toString();
    }

    /**
     * 执行失败后判定「当前到底落在哪种形态」，用于失败文案。
     *
     * <p>自动模式运行中降级后，会话模式可能还停在 CONTAINER，这里以进程的有效后端为准：
     * 已降为目录就写目录隔离，仍是容器但调用失败就写沙箱不可用。
     *
     * @return 面向用户的形态短标签
     */
    private String unavailableLabel() {
        try {
            SandboxMode active = facade.activeMode();
            if (active == SandboxMode.DIRECTORY) {
                return SandboxMode.DIRECTORY.label();
            }
        } catch (RuntimeException ignored) {
            // 形态读取失败只影响标签，不影响「命令未执行」这个结论
        }
        return "沙箱不可用";
    }

    /**
     * 取本次调用的容器探针；会话不合法或模式读取失败时返回 null（只影响【容器】标记）。
     *
     * @param rawSessionId 引擎原始 sessionId
     * @return 探针，可空
     */
    private SandboxCallProbe beginProbe(String rawSessionId) {
        if (rawSessionId == null || rawSessionId.isBlank()) {
            return null;
        }
        try {
            return SandboxCallProbe.beginForKey(facade, facade.sessionKey(rawSessionId));
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * 只读当前会话已显式落定的隔离形态；未落定或读不到时返回 null。
     *
     * <p>未落定不代表目录：自动模式下启动探测失败的新会话仍应交给门面懒启动探活。
     *
     * @param rawSessionId 引擎原始 sessionId
     * @return CONTAINER / DIRECTORY；未落定或无法判定时 null
     */
    private SandboxMode sessionModeOf(String rawSessionId) {
        try {
            return facade.sessionModeOf(facade.sessionKey(rawSessionId));
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * 从引擎上下文取 sessionId；缺失时交给门面拒绝，不在这里造占位值。
     *
     * @param runtimeContext 引擎上下文，可空
     * @return 原始 sessionId，可能为 null
     */
    private static String sessionId(RuntimeContext runtimeContext) {
        return runtimeContext == null ? null : runtimeContext.getSessionId();
    }

    /**
     * @param text 输出正文
     * @return 空输出时给一句可读占位，避免模型误以为工具没返回内容
     */
    private static String orNone(String text) {
        return text == null || text.isBlank() ? "（无）" : text;
    }

    /**
     * @param text 日志用文本
     * @return 单行化并截短，避免把多行输出整段写进日志
     */
    private static String brief(String text) {
        if (text == null) {
            return "";
        }
        String flat = text.replace('\r', ' ').replace('\n', ' ').trim();
        return flat.length() <= 200 ? flat : flat.substring(0, 200) + "…";
    }
}
