package com.agenthub.runtime.infra.agentscope.builtin;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import com.agenthub.runtime.domain.service.GeneratedFileMarker;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceAccessException;
import com.agenthub.runtime.domain.service.sandbox.SandboxCallMarker;
import com.agenthub.runtime.domain.service.sandbox.SandboxCallProbe;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceErrorTexts;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceFileEntry;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteMode;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteResult;
import com.agenthub.runtime.infra.agentscope.WorkspaceReadProperties;
import com.agenthub.runtime.infra.sandbox.DefaultWorkspaceSandboxFacade;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * 会话级文件读写工具，用于 Context Offloading：长文本落盘，只在对话里留路径。所属域：runtime 的 infra。
 * <p>
 * 三个 {@code @Tool(name)} 须与 tool_item.name 一致：workspaceWriteFile / workspaceReadFile / workspaceListFiles。
 * 同一 Bean 的多个 @Tool 会在注册时被一起挂上（见 {@code BuiltinToolkitAssembler}），
 * 因此绑定其中任意一个即视为启用整套文件能力，种子 SQL 三行应同时启用或同时停用。
 * <p>
 * <b>安全边界不在本类</b>：路径校验、沙箱前缀、可执行后缀黑名单全部由
 * {@link WorkspaceSandboxFacade} 负责。本类只做「工具语义」——参数解释、行号渲染、
 * 截断提示与中文失败文案，<b>不出现 Docker、不创建/销毁容器</b>。
 * 这样「模型主动落盘」与「运行时把超长工具结果自动落盘」共用同一套安全规则与后端。
 * <p>
 * 会话标识由 {@link RuntimeContext} 隐式注入，<b>不</b>作为工具参数暴露给模型，模型无法指定别人的目录。
 */
@Component
public class WorkspaceFileTool {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceFileTool.class);

    /** 对模型展示的虚拟路径前缀；与沙箱口径保持一致 */
    private static final String VIRTUAL_PREFIX = WorkspaceSandbox.VIRTUAL_PREFIX;
    /**
     * maxLines 参数的 schema 硬上限：只用于参数校验，实际窗口仍取 min(请求值, 配置窗口)。
     * <p>
     * 注解里的 maximum 必须是编译期常量，而真正的窗口来自 {@link WorkspaceReadProperties}；
     * 这里给一个远大于默认值的上限，避免模型传较大 maxLines 时被 schema 先挡掉。
     */
    private static final int MAX_READ_LINES_SCHEMA = 20_000;
    /** 单次写入后文件总字节上限，防止模型把整个上下文反复落盘把磁盘写满 */
    private static final long MAX_WRITE_BYTES = 4L * 1024 * 1024;
    /** 单次读取允许的最大字节数；与写入上限保持一致，避免一次把大文件读进堆 */
    private static final long MAX_READ_BYTES = 4L * 1024 * 1024;
    /** 目录列表最多返回条数，避免一次刷屏挤爆上下文 */
    private static final int MAX_LIST_ENTRIES = 200;
    /** 目录列表递归深度：允许子目录，但禁止深层嵌套 */
    private static final int MAX_LIST_DEPTH = 4;
    /**
     * 整文件读取的字符上限，供车间类内置工具（比对 / 汇总 / 扫描 / 填空）复用同一沙箱闸门。
     * 上限只防「把整份大文件塞进上下文」，正常样例文件远小于此值。
     */
    public static final int MAX_WHOLE_CHARS = 200_000;
    /** 整文件读取前先看字节数：字符上限的 4 倍足够覆盖 UTF-8 中文，超过即判定文件过大 */
    public static final long MAX_WHOLE_BYTES = 4L * MAX_WHOLE_CHARS;

    /** 所有落盘与读取路径的唯一门面；它内部再选目录或容器后端 */
    private final WorkspaceSandboxFacade facade;

    /** 面向模型的单次字符窗口；来自 {@link WorkspaceReadProperties}，不写死在读方法里 */
    private final int maxReadChars;

    /** 面向模型的单次行数窗口；来自 {@link WorkspaceReadProperties} */
    private final int maxReadLines;

    /**
     * 生产构造：只依赖门面与读取窗口配置，不依赖 Docker 或具体后端。
     *
     * @param facade         会话工作区沙箱门面
     * @param readProperties 读取窗口配置；为空时使用平台默认窗口
     */
    @Autowired
    public WorkspaceFileTool(WorkspaceSandboxFacade facade, WorkspaceReadProperties readProperties) {
        this.facade = facade;
        // 配置整体缺失或单项非正数时回落默认，避免把读取工具变成不可用
        this.maxReadChars = readProperties == null
                ? WorkspaceReadProperties.DEFAULT_MAX_CHARS : readProperties.effectiveMaxChars();
        this.maxReadLines = readProperties == null
                ? WorkspaceReadProperties.DEFAULT_MAX_LINES : readProperties.effectiveMaxLines();
    }

    /**
     * 兼容旧测试的构造：用给定路径校验器构造纯目录门面，并沿用平台默认读取窗口。
     * <p>
     * 生产环境不要走这个构造；它固定为目录隔离，无法覆盖容器后端。
     *
     * @param sandbox 现有路径校验器
     */
    public WorkspaceFileTool(WorkspaceSandbox sandbox) {
        this(DefaultWorkspaceSandboxFacade.directoryOnly(sandbox), new WorkspaceReadProperties());
    }

    /**
     * 兼容旧测试的构造：用给定路径校验器构造纯目录门面，并显式指定读取窗口。
     *
     * @param sandbox        现有路径校验器
     * @param readProperties 读取窗口配置
     */
    public WorkspaceFileTool(WorkspaceSandbox sandbox, WorkspaceReadProperties readProperties) {
        this(DefaultWorkspaceSandboxFacade.directoryOnly(sandbox), readProperties);
    }

    /**
     * @return 共用的沙箱门面，供车间工具复用同一套校验与后端
     */
    public WorkspaceSandboxFacade facade() {
        return facade;
    }

    /**
     * 写入文本到当前会话工作区。
     *
     * @param fileName        相对 /workspace/ 的文件名，可带子目录（如 notes/plan.md）；禁止绝对路径与 ..
     * @param content         要写入的文本，UTF-8；为空写空文件
     * @param append          true 追加到末尾，false 或缺省覆盖写
     * @param runtimeContext  引擎注入的会话上下文，只用于取 sessionId，不进 JSON Schema
     * @return 给模型看的成功/失败文本；任何失败都转成可读中文，不抛给引擎
     */
    @Tool(
            name = "workspaceWriteFile",
            description = "把长文本写入当前会话的工作区文件，返回可引用的虚拟路径 /workspace/文件名。"
                    + "适用于把超长的中间结果、清单、草稿落盘，避免占满对话上下文；"
                    + "随后用 workspaceReadFile 按行号精确读取。只允许相对文件名，禁止脚本与可执行后缀。"
                    + "工作区经当前会话沙箱访问：容器可用时在容器内写入，否则为可见的目录隔离。",
            readOnly = false,
            concurrencySafe = false)
    public String writeFile(
            @ToolParam(name = "fileName", description = "相对文件名，可带子目录，如 notes/plan.md；不要以 / 开头，不要含 ..") String fileName,
            @ToolParam(name = "content", description = "要写入的文本内容（UTF-8）") String content,
            @ToolParam(
                    name = "append",
                    description = "true 表示追加到已有文件末尾；false 或不传表示覆盖写入",
                    required = false)
            Boolean append,
            RuntimeContext runtimeContext
    ) {
        if (content == null) {
            return "写入失败：content 不能为空；确实要清空文件请传入空字符串。";
        }
        // 只读一次调用前的沙箱模式；成功返回后再读一次，前后都是容器才加【容器】标记
        SandboxCallProbe probe = SandboxCallProbe.beginForRawSession(facade, sessionId(runtimeContext));
        try {
            boolean appending = Boolean.TRUE.equals(append);
            WorkspaceWriteMode mode = appending ? WorkspaceWriteMode.APPEND : WorkspaceWriteMode.OVERWRITE;
            byte[] body = content.getBytes(StandardCharsets.UTF_8);
            WorkspaceWriteResult result = facade.write(sessionId(runtimeContext), fileName, body, mode, MAX_WRITE_BYTES);

            String virtualPath = VIRTUAL_PREFIX + result.relativePath();
            // 已各自更名的旧短名会被改到写手那份正式文件：明确告诉模型这次真正落在哪，
            // 后续读写继续用这个正式路径，不要以为自己还在操作旧短名
            boolean relocated = !normalized(fileName).equalsIgnoreCase(result.relativePath());
            // 首句按约定文案原样返回，附注只补「追加还是覆盖」与当前体积，便于模型判断要不要继续写
            String text = "文件已成功写入。你可以通过路径 " + virtualPath + " 在后续任务中引用它。"
                    + "（" + (appending ? "追加" : "覆盖") + "写入 " + result.writtenBytes() + " 字节，当前共 "
                    + result.totalSize() + " 字节）"
                    + (relocated ? "注意：该文件已按此前「分别改名」的选择落到正式文件 " + virtualPath
                    + "，后续请直接使用这个路径。" : "");
            // 产物标记：运行时会在工具返回给引擎之前物理剔除，模型看不到这段机械字符；
            // 它只是给「SSE / 事件」层识别「本轮生成了哪个文件」用的结构化信号。
            // 体积取写入后的真实字节数，而不是本次写入量：追加写入时前者才是可下载的完整大小。
            // 容器标记放在最前：后续截断只可能发生在尾部，标记不会因为结果过长被裁掉。
            return withSandboxMarker(text, probe) + "\n"
                    + GeneratedFileMarker.mark(result.relativePath(), result.totalSize());
        } catch (WorkspaceAccessException rejected) {
            return "写入失败：" + WorkspaceErrorTexts.scrub(rejected.getMessage());
        } catch (RuntimeException ex) {
            // 后端异常可能含本机路径，只进日志；模型侧只给可行动的一句话
            log.warn("[Agent][workspaceWriteFile] 写入失败 err={}", WorkspaceErrorTexts.scrub(ex.getMessage()));
            return "写入失败：工作区暂不可用，请稍后重试或换一个文件名。";
        }
    }

    /**
     * 按行号读取当前会话工作区的文件。
     * <p>
     * 单次窗口由 {@link WorkspaceReadProperties} 决定（默认 32,768 字符 / 2,000 行，先到先截断）。
     * 字符窗口只计文件正文，行号前缀不占窗口；因此 20~30KB 的普通源码一次即可读完。
     * 超过窗口仍保留 {@code startLine} 分段续读，回执会给出已返回范围、文件总量与下一段位置。
     *
     * @param fileName       相对文件名，与写入时一致
     * @param startLine      起始行号，从 1 开始，缺省 1；用于接续上次被截断的位置
     * @param maxLines       本次最多返回多少行，缺省按配置窗口；上限也由配置窗口夹紧
     * @param runtimeContext 引擎注入的会话上下文
     * @return 带 {@code 行号 | 正文} 前缀的内容；被截断时末尾附范围 / 总量 / 续读指引
     */
    @Tool(
            name = "workspaceReadFile",
            description = "读取当前会话工作区文件的指定行范围，返回带行号的内容（格式：行号 | 正文）。"
                    + "单次默认最多返回 32768 字符或 2000 行（先到先截断），普通源码通常一次读完；"
                    + "超出会截断并提示用 startLine 继续读。"
                    + "适用于读取之前用 workspaceWriteFile 落盘的长文本，或工具结果被截断后落盘的文件。"
                    + "工作区经当前会话沙箱访问：容器可用时在容器内读取，否则为可见的目录隔离。",
            readOnly = true)
    public String readFile(
            @ToolParam(name = "fileName", description = "相对文件名，可带子目录，如 notes/plan.md") String fileName,
            @ToolParam(name = "startLine", description = "从第几行开始读，从 1 开始，缺省 1", required = false)
            @BuiltinParam(minimum = 1, defaultValue = "1") Integer startLine,
            @ToolParam(name = "maxLines", description = "本次最多读多少行；缺省按平台读取窗口（默认 2000 行）", required = false)
            @BuiltinParam(minimum = 1, maximum = MAX_READ_LINES_SCHEMA, defaultValue = "2000") Integer maxLines,
            RuntimeContext runtimeContext
    ) {
        int from = startLine == null || startLine < 1 ? 1 : startLine;
        // 请求值只能把窗口调小，不能越过配置的平台窗口
        int limit = maxLines == null || maxLines < 1 ? maxReadLines : Math.min(maxLines, maxReadLines);
        // 只读一次调用前的沙箱模式；成功返回后再读一次，前后都是容器才加【容器】标记
        SandboxCallProbe probe = SandboxCallProbe.beginForRawSession(facade, sessionId(runtimeContext));
        try {
            byte[] bytes = facade.read(sessionId(runtimeContext), fileName, MAX_READ_BYTES);
            String text = new String(bytes, StandardCharsets.UTF_8);
            List<String> lines = text.lines().toList();

            // 回执用实际落到的正式路径：写手仍按旧短名读时，也如实告诉他读的是哪一份文件
            String actualPath = facade.actualPath(sessionId(runtimeContext), fileName);
            StringBuilder body = new StringBuilder();
            body.append("文件 ").append(VIRTUAL_PREFIX).append(actualPath).append(" 的内容（行号 | 正文）：\n");

            int emitted = 0;
            // 字符预算只计文件正文（含换行），行号前缀属于展示格式，不占读取窗口
            int used = 0;
            // 本次实际返回的首 / 末行号；用于截断回执写清范围
            int firstLineNo = 0;
            int lastLineNo = 0;
            // resumeAt 非空表示还有没读到的内容，作为下次的 startLine 回给模型
            Integer resumeAt = null;
            String oversizeNote = null;
            for (int index = 0; index < lines.size(); index++) {
                int lineNo = index + 1;
                // 起始行之前的内容直接跳过，不占字符预算
                if (lineNo < from) {
                    continue;
                }
                if (emitted >= limit) {
                    // 行数窗口用完：下一行整行留给下一轮
                    resumeAt = lineNo;
                    break;
                }
                String line = lines.get(index);
                String prefix = lineNo + " | ";
                int cost = line.length() + 1;
                if (used + cost > maxReadChars) {
                    int room = maxReadChars - used - 1;
                    if (room > 0) {
                        // 整行放不下：只裁这一行，仍带出行号，并明确告知这行被裁过，避免模型以为文件内容就这么多
                        String clipped = line.length() <= room ? line : line.substring(0, room);
                        body.append(prefix).append(clipped).append('\n');
                        emitted++;
                        if (firstLineNo == 0) {
                            firstLineNo = lineNo;
                        }
                        lastLineNo = lineNo;
                        if (clipped.length() < line.length()) {
                            oversizeNote = "第 " + lineNo + " 行过长，已截断显示前 " + clipped.length() + " 个字符";
                        }
                        resumeAt = lineNo + 1;
                    } else {
                        // 字符预算已耗尽：这一行整体留到下一轮，行号不推进
                        resumeAt = lineNo;
                    }
                    break;
                }
                body.append(prefix).append(line).append('\n');
                used += cost;
                emitted++;
                if (firstLineNo == 0) {
                    firstLineNo = lineNo;
                }
                lastLineNo = lineNo;
            }

            if (emitted == 0) {
                // 行号越界与「单行比整个窗口还长」是两回事，错误文案要能区分，模型才知道下一步怎么改
                if (from > lines.size()) {
                    return "读取失败：start_line=" + from + " 已超出文件末尾（该文件共 " + lines.size() + " 行）。";
                }
                return "读取失败：第 " + from + " 行超出单次读取窗口（" + maxReadChars
                        + " 字符），无法返回；请增大 agenthub.runtime.workspace-read.max-chars 或拆分该行。";
            }
            if (oversizeNote != null) {
                body.append("…（").append(oversizeNote).append("）\n");
            }
            if (resumeAt != null) {
                // 截断回执必须让模型知道「读到了哪、文件多大、下一段从哪开始」，避免重叠或反复通读
                body.append("…（内容过长已截断：本次返回第 ").append(firstLineNo).append("~").append(lastLineNo)
                        .append(" 行，文件共 ").append(lines.size()).append(" 行、").append(text.length())
                        .append(" 字符；请使用 start_line=").append(resumeAt).append(" 继续读取）");
            }
            return withSandboxMarker(body.toString(), probe);
        } catch (WorkspaceAccessException rejected) {
            return "读取失败：" + WorkspaceErrorTexts.scrub(rejected.getMessage());
        } catch (RuntimeException ex) {
            log.warn("[Agent][workspaceReadFile] 读取失败 err={}", WorkspaceErrorTexts.scrub(ex.getMessage()));
            return "读取失败：文件读取异常，请稍后重试。";
        }
    }

    /**
     * 列出当前会话工作区里的文件。
     *
     * @param runtimeContext 引擎注入的会话上下文
     * @return 文件名（含子目录相对路径）与大小，按名称排序；空目录时明确告知
     */
    @Tool(
            name = "workspaceListFiles",
            description = "列出当前会话工作区里的所有文件及大小，用来确认之前落盘了哪些文件、该读哪个。无需参数。"
                    + "工作区经当前会话沙箱访问：容器可用时在容器内列出，否则为可见的目录隔离。",
            readOnly = true)
    public String listFiles(RuntimeContext runtimeContext) {
        // 只读一次调用前的沙箱模式；成功返回后再读一次，前后都是容器才加【容器】标记
        SandboxCallProbe probe = SandboxCallProbe.beginForRawSession(facade, sessionId(runtimeContext));
        try {
            List<WorkspaceFileEntry> entries = facade.listWithSessionRoot(sessionId(runtimeContext),
                    MAX_LIST_DEPTH, MAX_LIST_ENTRIES + 1);
            if (entries.isEmpty()) {
                return withSandboxMarker("当前会话工作区还没有任何文件。可以先用 workspaceWriteFile 落盘长文本。", probe);
            }
            boolean overflow = entries.size() > MAX_LIST_ENTRIES;
            if (overflow) {
                entries = entries.subList(0, MAX_LIST_ENTRIES);
            }

            StringBuilder body = new StringBuilder();
            body.append("当前会话工作区共 ").append(entries.size()).append(" 个文件（路径前缀 ")
                    .append(VIRTUAL_PREFIX).append("）：\n");
            for (WorkspaceFileEntry entry : entries) {
                body.append("- ").append(VIRTUAL_PREFIX).append(entry.relativePath())
                        .append("（").append(entry.size() < 0 ? "大小未知" : formatBytes(entry.size())).append("）\n");
            }
            if (overflow) {
                body.append("…（文件过多，仅列出前 ").append(MAX_LIST_ENTRIES).append(" 个）");
            }
            return withSandboxMarker(body.toString().trim(), probe);
        } catch (WorkspaceAccessException rejected) {
            return "列出文件失败：" + WorkspaceErrorTexts.scrub(rejected.getMessage());
        } catch (RuntimeException ex) {
            log.warn("[Agent][workspaceListFiles] 列目录失败 err={}", WorkspaceErrorTexts.scrub(ex.getMessage()));
            return "列出文件失败：工作区目录读取异常，请稍后重试。";
        }
    }

    /**
     * 把整份文件读成 UTF-8 文本，供车间类内置工具（比对 / 汇总 / 扫描 / 填空）做结构化解析。
     *
     * <p>与 {@link #readFile} 的分工：那个面向模型，加行号并分段截断；这个面向程序，
     * 一次读全。为避免把超大文件读进内存，超过 {@link #MAX_WHOLE_CHARS} 字符即拒绝，
     * 并给出可行动的提示（拆文件），而不是静默截断后算错结果。
     *
     * @param runtimeContext 引擎注入的会话上下文
     * @param fileName       相对 /workspace/ 的文件名
     * @return 文件全文（可能为空串）
     * @throws WorkspaceAccessException 会话缺失、路径越界、文件不存在或超过单文件上限
     */
    public String readWholeText(RuntimeContext runtimeContext, String fileName) {
        byte[] bytes = readWholeBytes(runtimeContext, fileName, MAX_WHOLE_BYTES);
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (text.length() > MAX_WHOLE_CHARS) {
            throw new WorkspaceAccessException("文件内容超过 " + MAX_WHOLE_CHARS
                    + " 字符，超出单文件解析上限，请先拆分成多个文件。");
        }
        return text;
    }

    /**
     * 把整份文件读成字节，供表格等二进制解析器复用同一沙箱闸门。
     *
     * @param runtimeContext 会话上下文
     * @param fileName       相对文件名
     * @param maxBytes       允许读取的最大字节数
     * @return 文件原始字节
     * @throws WorkspaceAccessException 会话缺失、路径越界、文件不存在或超过上限
     */
    public byte[] readWholeBytes(RuntimeContext runtimeContext, String fileName, long maxBytes) {
        try {
            return facade.read(sessionId(runtimeContext), fileName, maxBytes);
        } catch (WorkspaceAccessException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            log.warn("[Agent][readWholeBytes] 读取失败 file={} err={}", fileName,
                    WorkspaceErrorTexts.scrub(ex.getMessage()));
            throw new WorkspaceAccessException("文件读取失败，请稍后重试。");
        }
    }

    /**
     * 供车间工具写结果文件：走与 workspaceWriteFile 同一条门面与后缀闸门。
     *
     * @param runtimeContext 会话上下文
     * @param fileName       相对文件名
     * @param content        结果正文
     * @param mode           覆盖 / 追加 / 仅新建
     * @param maxBytes       单文件字节上限
     * @return 写入结果
     * @throws WorkspaceAccessException 校验或写入失败
     */
    public WorkspaceWriteResult writeRaw(RuntimeContext runtimeContext, String fileName, byte[] content,
                                         WorkspaceWriteMode mode, long maxBytes) {
        return facade.write(sessionId(runtimeContext), fileName, content, mode, maxBytes);
    }

    /**
     * 供目录清单工具复用门面的列目录能力。
     *
     * @param runtimeContext 会话上下文
     * @param maxDepth       递归深度
     * @param maxEntries     最多条数
     * @return 文件条目
     * @throws WorkspaceAccessException 会话缺失或目录不可读
     */
    public List<WorkspaceFileEntry> listEntries(RuntimeContext runtimeContext, int maxDepth, int maxEntries) {
        // 面向模型 /workspace/ 的清单：旧根 LEGACY 文件也要可见
        return facade.listWithSessionRoot(sessionId(runtimeContext), maxDepth, maxEntries);
    }

    /**
     * @param runtimeContext 会话上下文
     * @return 归一化会话键，供工具侧打诊断日志
     * @throws WorkspaceAccessException 会话缺失
     */
    public String sessionKey(RuntimeContext runtimeContext) {
        return facade.sessionKey(sessionId(runtimeContext));
    }

    /**
     * 供下载接口复用的沙箱路径解析。<b>这是本类唯一的对外安全出口</b>，
     * 下载 Controller 必须调用它，禁止另写一套路径拼接。
     *
     * <p>与工具方法的区别在于会话标识来源：工具从引擎的 {@link RuntimeContext} 拿，
     * 下载从 HTTP 的 sessionId 拿。归一规则仍走同一份沙箱门面，
     * 因此 {@code trial-12-agent-3-987} 与 {@code trial-12} 指向同一个会话目录。
     *
     * @param sessionId 试跑会话主键（前端传来的数字串）
     * @param fileName  相对文件名，可带 {@code /workspace/} 前缀
     * @return 已通过 canonicalPath 前缀校验的文件路径，调用方须再确认其是普通文件
     * @throws WorkspaceAccessException 工作区不可用、文件名非法或路径越界
     */
    public Path resolveForDownload(String sessionId, String fileName) {
        // 与工具侧同一条闸门：绝对路径、盘符、.. 与符号链接越界都在门面里被拦下
        return facade.resolveHostPath("trial-" + sessionId, fileName);
    }

    /**
     * 剥掉虚拟前缀只用于回显，不参与路径解析。
     */
    private static String normalized(String fileName) {
        String value = fileName == null ? "" : fileName.trim().replace('\\', '/');
        if (value.startsWith(VIRTUAL_PREFIX)) {
            return value.substring(VIRTUAL_PREFIX.length());
        }
        if (value.startsWith("workspace/")) {
            return value.substring("workspace/".length());
        }
        return value;
    }

    /**
     * 成功结果按本次调用的真实后端补容器标记。
     *
     * <p>探针为空、调用前不是容器、或调用后已降级为目录，都不加标记；只影响展示文本，
     * 不改返回给模型的业务正文（包装层会在回灌前剔除标记）。
     *
     * @param text  工具成功文案
     * @param probe 本次调用探针，可空
     * @return 容器调用带标记的文案，其余原样
     */
    private static String withSandboxMarker(String text, SandboxCallProbe probe) {
        return SandboxCallMarker.markIfContainer(text, probe != null && probe.usedContainer());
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
     * @param bytes 字节数
     * @return 供人阅读的大小文本
     */
    private static String formatBytes(long bytes) {
        if (bytes < 1024L) {
            return bytes + " B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024.0) {
            return String.format(Locale.ROOT, "%.1f KB", kb);
        }
        return String.format(Locale.ROOT, "%.1f MB", kb / 1024.0);
    }
}
