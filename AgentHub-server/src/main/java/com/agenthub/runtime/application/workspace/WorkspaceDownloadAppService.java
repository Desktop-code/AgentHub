package com.agenthub.runtime.application.workspace;

import com.agenthub.common.error.BizException;
import com.agenthub.common.error.ErrorCode;
import com.agenthub.runtime.application.TrialAccess;
import com.agenthub.runtime.domain.model.WorkspaceManifestEntry;
import com.agenthub.runtime.domain.model.WorkspaceRunKind;
import com.agenthub.runtime.domain.repository.WorkspaceManifestRepository;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceAccessException;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceFileTool;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceSandbox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * 工作区文件下载。所属域：runtime。
 *
 * <p>前端只传短文件名。名字先走 {@link WorkspaceFileTool#resolveForDownload}，
 * 绝对路径、{@code ..}、{@code .run} 与符号链接越界都在那里拒绝。
 * 名字合法之后，再按文件<b>当前所在位置</b>取字节：还在这次运行的临时目录里就读那一份，
 * 已经上交到会话根才读会话根。不把文件提前拷到会话根，也不因下载删掉临时目录。
 *
 * <p>为什么归属校验单独做：路径闸门只能保证文件落在<b>某个</b>会话沙箱内，
 * 挡不住「拿着别人的 sessionId 来下载」。因此先用 {@link TrialAccess} 确认该会话属于当前登录用户，
 * 再做路径解析——顺序不能反，否则等于给未授权请求开放了目录探测能力。
 */
@Service
public class WorkspaceDownloadAppService {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceDownloadAppService.class);

    /** 运行目录嵌套上限：会话根下的 {@code .run} 再套方案 / 工作流 / 线路，够用且防止符号链接绕圈 */
    private static final int MAX_RUN_DEPTH = 8;

    private final WorkspaceFileTool files;
    private final TrialAccess access;
    private final WorkspaceSandboxFacade facade;
    private final WorkspaceManifestRepository manifests;

    /**
     * Spring 装配：清单用于按候选主键下载冲突副本。
     *
     * @param files     沙箱解析与文件系统访问
     * @param access    会话归属校验（只认当前登录用户）
     * @param facade    当前运行沙箱根解析；运行中文件尚未上交时从这里取
     * @param manifests 会话文件清单
     */
    @Autowired
    public WorkspaceDownloadAppService(WorkspaceFileTool files, TrialAccess access,
                                       WorkspaceSandboxFacade facade, WorkspaceManifestRepository manifests) {
        this.files = files;
        this.access = access;
        this.facade = facade;
        this.manifests = manifests;
    }

    /**
     * 兼容旧装配：只支持按文件名下载，不提供冲突候选下载。
     *
     * @param files  沙箱解析与文件系统访问
     * @param access 会话归属校验
     * @param facade 当前运行沙箱根解析
     */
    public WorkspaceDownloadAppService(WorkspaceFileTool files, TrialAccess access,
                                       WorkspaceSandboxFacade facade) {
        this(files, access, facade, null);
    }

    /**
     * 解析出可下载的文件。
     *
     * <p>归属校验用 {@link TrialAccess#requireWorkspace}：工作台按会话认，
     * 画布调试按运行主键认（它没有会话，沙箱目录同样叫 {@code trial-<runId>}）。
     *
     * @param sessionId 工作台会话主键，或画布调试的 {@code workflow_run} 主键
     * @param fileName  相对文件名，可带 /workspace/ 前缀；不接受绝对路径、{@code ..} 或 {@code .run}
     * @return 已校验的文件描述（路径 + 展示用短文件名）
     * @throws BizException 会话 / 运行不属于当前用户、文件名非法、路径越界或文件不存在
     */
    public Downloadable resolve(Long sessionId, String fileName) {
        // 先确认归属：越权请求不应该走到任何文件系统操作
        access.requireWorkspace(sessionId);
        Path path;
        try {
            // 名字闸门仍对着会话根做一遍：非法名字在这里被拒绝，不会带着去扫运行目录
            Path sessionPath = files.resolveForDownload(String.valueOf(sessionId), fileName);
            path = locateCurrent(sessionId, fileName, sessionPath);
        } catch (WorkspaceAccessException ex) {
            // 拒绝原因已是人话，且不含绝对路径；按参数错误返回，不暴露内部目录结构
            throw new BizException(ErrorCode.BAD_REQUEST, ex.getMessage());
        }
        if (!Files.isRegularFile(path)) {
            // 区分「是目录」：多半是前端把子目录名当文件名传了，提示比「不存在」更有用
            if (Files.isDirectory(path)) {
                throw new BizException(ErrorCode.BAD_REQUEST, "这是一个目录，无法下载。");
            }
            throw new BizException(ErrorCode.NOT_FOUND, "文件不存在，可能已被清理或尚未生成。");
        }
        if (!Files.isReadable(path)) {
            throw new BizException(ErrorCode.INTERNAL, "文件暂时不可读，请稍后重试。");
        }
        return new Downloadable(path, baseName(fileName));
    }

    /**
     * 按清单主键下载一份冲突候选。归属先校验，再按清单里的存储位置解析；
     * 旁路副本名（{@code .ah-conflict/...}）只在服务端出现，不交给前端拼路径。
     *
     * @param sessionId 工作台会话主键，或画布调试的运行主键
     * @param entryId   清单主键
     * @return 已校验的文件描述
     * @throws BizException 会话 / 运行不属于当前用户、候选已被替代或文件不存在
     */
    public Downloadable resolveEntry(Long sessionId, Long entryId) {
        if (manifests == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "当前环境不支持按候选下载。");
        }
        access.requireWorkspace(sessionId);
        WorkspaceManifestEntry entry = manifests.findById(entryId)
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "文件不存在，可能已被清理。"));
        // 清单主键不能跨会话使用：必须仍属于本次鉴权的会话长期根
        String raw = "trial-" + sessionId;
        if (!raw.equals(entry.getSessionKey())) {
            throw new BizException(ErrorCode.FORBIDDEN, "不能下载其他会话的产物");
        }
        if (entry.getStatus() == WorkspaceManifestEntry.Status.SUPERSEDED) {
            throw new BizException(ErrorCode.NOT_FOUND, "这份版本已被替代，请刷新后查看最新候选。");
        }
        Path path;
        try {
            path = facade.resolveStoredPath(raw, entry.getStoragePath());
        } catch (WorkspaceAccessException ex) {
            throw new BizException(ErrorCode.BAD_REQUEST, ex.getMessage());
        }
        if (!Files.isRegularFile(path) || !Files.isReadable(path)) {
            throw new BizException(ErrorCode.NOT_FOUND, "文件不存在，可能已被清理或尚未生成。");
        }
        return new Downloadable(path, baseName(entry.getLogicalPath()));
    }

    /**
     * 把文件流式写进响应。由 Controller 在设好响应头之后调用。
     *
     * @param file     已校验的文件
     * @param response 输出流来源
     * @throws IOException 写出失败（客户端中途断开也会走到这里）
     */
    public void write(Downloadable file, OutputStream response) throws IOException {
        // 用 transferTo 走内核级零拷贝通道，避免把整个文件读进堆内存：
        // 工作区允许 4MB 单文件，多用户并发时一次性 readAllBytes 会明显吃内存
        try (var in = Files.newInputStream(file.path())) {
            in.transferTo(response);
            response.flush();
        } catch (IOException ex) {
            // 客户端取消下载属常见情况，只记一句，不把堆栈刷进日志
            log.warn("[Agent][download] 写出中断 file={} err={}", file.path().getFileName(), ex.getMessage());
            throw ex;
        }
    }

    /**
     * 下载用的文件描述。
     *
     * @param path     已通过沙箱校验的真实路径
     * @param fileName 展示用文件名（只取末段，已去掉任何目录前缀）
     */
    public record Downloadable(Path path, String fileName) {
    }

    /**
     * 在已经通过名字闸门的前提下，选出这份短名文件的当前副本。
     *
     * <p>候选有三处：会话根（已上交）、仍登记着的运行作用域、会话下还在的
     * {@code .run/<类型>-<编码>-<运行编号>}（含线路与内层运行）。取修改时间最新的一份，
     * 时间相同则优先运行目录——运行中刚写出、还没上交的文件应落在那里，
     * 上交之后临时目录会被收掉，会话根才成为唯一副本。
     * 只读，不拷贝、不删除。
     *
     * @param sessionId   已校验归属的会话主键
     * @param fileName    已通过名字闸门的相对文件名
     * @param sessionPath 会话根上的对应路径；文件可能还不在那里
     * @return 当前副本；都没有时退回会话根路径，由调用方报不存在
     */
    private Path locateCurrent(Long sessionId, String fileName, Path sessionPath) {
        CandidateBox box = new CandidateBox();
        Path sessionRoot = null;
        try {
            // 先归一成真实路径，后面用 startsWith 判断运行目录有没有跑出会话
            sessionRoot = facade.longTermSessionRoot("trial-" + sessionId).toRealPath();
        } catch (IOException | WorkspaceAccessException ex) {
            // 会话根暂时不可用：下面仍试活动作用域，避免把「目录没就绪」说成文件不存在
            log.warn("[Agent][download] 会话根不可用 sessionId={} err={}", sessionId, ex.getClass().getSimpleName());
        }
        if (sessionRoot != null) {
            offer(box, sessionRoot, sessionPath, false);
        }
        // 运行线程还在时，登记里的作用域就是这次运行；停住后登记会清掉，再靠磁盘上的运行目录
        for (WorkspaceScope active : WorkspaceActiveRunRegistry.scopes(sessionId)) {
            try {
                Path candidate = facade.resolveHostPath(active.scopedSessionId(), fileName);
                if (sessionRoot != null) {
                    offer(box, sessionRoot, candidate, true);
                }
            } catch (WorkspaceAccessException ex) {
                // 某一条作用域解析失败不影响其他位置
            }
        }
        if (sessionRoot != null) {
            considerRunTree(sessionRoot.resolve(WorkspaceSandbox.RUN_DIR), sessionRoot, fileName,
                    0, box, new HashSet<>());
        }
        return box.best != null ? box.best : sessionPath;
    }

    /**
     * 从某个 {@code .run} 容器往下找运行沙箱，只认平台自己的运行目录和线路目录。
     *
     * @param runContainer 名为 {@code .run} 的目录；不存在则直接返回
     * @param sessionRoot  会话长期根，候选文件必须落在这里面
     * @param fileName     相对短名
     * @param depth        当前嵌套层，从 0 开始
     * @param box          当前最优副本
     * @param visited      已走过的真实目录，挡住符号链接绕回
     */
    private void considerRunTree(Path runContainer, Path sessionRoot, String fileName, int depth,
                                 CandidateBox box, Set<Path> visited) {
        if (depth > MAX_RUN_DEPTH || runContainer == null || !Files.isDirectory(runContainer)) {
            return;
        }
        Path realContainer;
        try {
            realContainer = runContainer.toRealPath();
        } catch (IOException ex) {
            return;
        }
        // 跑出本会话，或绕回已经看过的目录：都不当作这次运行的临时目录
        if (!realContainer.startsWith(sessionRoot) || !visited.add(realContainer)) {
            return;
        }
        try (var children = Files.newDirectoryStream(realContainer)) {
            for (Path child : children) {
                if (!Files.isDirectory(child) || !runDirectory(fileNameOf(child))) {
                    continue;
                }
                considerSandbox(child, sessionRoot, fileName, box);
                considerLanes(child, sessionRoot, fileName, depth, box, visited);
                considerRunTree(child.resolve(WorkspaceSandbox.RUN_DIR), sessionRoot, fileName,
                        depth + 1, box, visited);
            }
        } catch (IOException ex) {
            log.warn("[Agent][download] 运行目录暂时读不了 err={}", ex.getClass().getSimpleName());
        }
    }

    /**
     * 运行根下的 {@code lane-N} 是另一份沙箱；线路里还可以再挂内层运行。
     */
    private void considerLanes(Path runDir, Path sessionRoot, String fileName, int depth,
                               CandidateBox box, Set<Path> visited) {
        if (!Files.isDirectory(runDir)) {
            return;
        }
        try (var children = Files.newDirectoryStream(runDir)) {
            for (Path child : children) {
                if (!Files.isDirectory(child) || !laneDirectory(fileNameOf(child))) {
                    continue;
                }
                considerSandbox(child, sessionRoot, fileName, box);
                considerRunTree(child.resolve(WorkspaceSandbox.RUN_DIR), sessionRoot, fileName,
                        depth + 1, box, visited);
            }
        } catch (IOException ex) {
            log.warn("[Agent][download] 线路目录暂时读不了 err={}", ex.getClass().getSimpleName());
        }
    }

    /**
     * 把短名解析到某一个运行沙箱里。解析失败或越出会话根都跳过，不把内部路径回给调用方。
     */
    private void considerSandbox(Path sandboxRoot, Path sessionRoot, String fileName, CandidateBox box) {
        Path realRoot;
        try {
            realRoot = sandboxRoot.toRealPath();
        } catch (IOException ex) {
            return;
        }
        if (!realRoot.startsWith(sessionRoot)) {
            return;
        }
        Path candidate;
        try {
            candidate = WorkspaceSandbox.resolveUnder(realRoot, fileName, false);
        } catch (WorkspaceAccessException ex) {
            return;
        }
        offer(box, sessionRoot, candidate, true);
    }

    /**
     * 记下一份可读的普通文件。修改时间更新的胜出；时间相同则运行目录优先于会话根。
     */
    private void offer(CandidateBox box, Path sessionRoot, Path candidate, boolean runCopy) {
        try {
            if (!Files.isRegularFile(candidate)) {
                return;
            }
            Path real = candidate.toRealPath();
            Path rootReal = sessionRoot.toRealPath();
            if (!real.startsWith(rootReal)) {
                return;
            }
            box.consider(real, Files.getLastModifiedTime(real), runCopy);
        } catch (IOException ex) {
            // 读不到或已消失：换下一处，不把这次下载判失败
        }
    }

    /**
     * @param name 目录名
     * @return true 表示 {@code agent-} / {@code plan-} / {@code workflow-} 开头的运行目录
     */
    private static boolean runDirectory(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        for (WorkspaceRunKind kind : WorkspaceRunKind.values()) {
            if (lower.startsWith(kind.directoryPrefix() + "-")) {
                return true;
            }
        }
        return false;
    }

    /**
     * @param name 目录名
     * @return true 表示 {@code lane-数字}，不把 {@code lane-notes} 当成线路
     */
    private static boolean laneDirectory(String name) {
        if (name == null || !name.regionMatches(true, 0, "lane-", 0, 5)) {
            return false;
        }
        String index = name.substring(5);
        if (index.isEmpty()) {
            return false;
        }
        for (int i = 0; i < index.length(); i++) {
            if (!Character.isDigit(index.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * @param path 目录
     * @return 末段名字；空路径为空串
     */
    private static String fileNameOf(Path path) {
        Path name = path == null ? null : path.getFileName();
        return name == null ? "" : name.toString();
    }

    /**
     * 下载时比较出来的当前副本。时间相同优先运行目录，避免把会话根上更早的一份当成刚写出的文件。
     */
    private static final class CandidateBox {
        private Path best;
        private FileTime bestTime;
        private boolean bestFromRun;

        /**
         * @param path    已确认落在会话内的真实文件
         * @param time    修改时间
         * @param runCopy true 表示来自运行临时目录
         */
        private void consider(Path path, FileTime time, boolean runCopy) {
            if (best == null
                    || time.compareTo(bestTime) > 0
                    || (time.compareTo(bestTime) == 0 && runCopy && !bestFromRun)) {
                best = path;
                bestTime = time;
                bestFromRun = runCopy;
            }
        }
    }

    /**
     * 从入参里取末段文件名：Content-Disposition 只需要名字，带路径会让浏览器行为不可预期。
     *
     * @param raw 原始入参
     * @return 末段文件名
     */
    private static String baseName(String raw) {
        String normalized = raw == null ? "" : raw.trim().replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        String name = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        // 末段仍可能被伪装成 . 或 ..：这类名字没有下载价值，直接退回一个安全占位
        return name.isBlank() || ".".equals(name) || "..".equals(name) ? "download" : name;
    }
}
