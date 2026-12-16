package com.agenthub.runtime.api;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.agenthub.runtime.application.workspace.WorkspaceDownloadAppService;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Agent 产物下载。所属域：runtime。
 *
 * <p>身份是平台登录用户：Sa-Token 拦截器覆盖 {@code /api/**}，
 * 再叠加 {@code runtime:trial:list} 权限码，与会话查询/事件回放同级别——
 * 能看到会话（或自己那条调试运行）的人才能下载它的产物，权限口径不另起一套。
 *
 * <p>安全边界（硬性）：前端传来的文件名<b>必须</b>先走
 * {@link com.agenthub.runtime.infra.agentscope.builtin.WorkspaceFileTool#resolveForDownload}，
 * 与写文件共用同一份 canonicalPath 前缀校验。禁止在本类里自己拼目录或做 startsWith 判断，
 * 否则符号链接、Windows 8.3 短名、盘符等绕过路径会重新出现。
 * 名字合法之后，文件若还在本次运行的临时目录里，由服务端按当前所在位置取字节；
 * 不接受调用方传入 {@code .run} 或绝对路径。
 */
@RestController
@RequestMapping("/api/runtime/workspace")
public class WorkspaceDownloadController {

    private final WorkspaceDownloadAppService downloads;

    /**
     * @param downloads 归属校验 + 沙箱解析 + 流式写出
     */
    public WorkspaceDownloadController(WorkspaceDownloadAppService downloads) {
        this.downloads = downloads;
    }

    /**
     * 下载本会话 / 本次调试运行工作区里的一个文件。
     *
     * <p>为什么返回 void 而不是 {@code Result<T>}：响应体就是文件字节流，
     * 套一层 JSON 包等于让浏览器下载到一段 Base64 或一个错误对象。
     * 失败时仍由全局异常处理器返回标准 {@code Result}，
     * 但那时代码已抛异常、响应体尚未写出，不会产生半截文件。
     *
     * @param sessionId 工作台会话主键；画布调试传运行主键（它没有会话，沙箱同样按 run 命名）
     * @param fileName  相对工作区根的文件名，可带子目录；与 entryId 二选一
     * @param entryId   冲突候选的清单主键；传了它就不再从 query 拼文件名
     * @param response  直接写字节流
     * @throws IOException 写出中断
     */
    @SaCheckPermission(RuntimePermissions.LIST)
    @GetMapping("/download")
    public void download(@RequestParam Long sessionId,
                         @RequestParam(required = false) String fileName,
                         @RequestParam(required = false) Long entryId,
                         HttpServletResponse response) throws IOException {
        // 冲突候选按清单主键下载，旁路存储名由服务端解析；普通下载仍用短文件名
        WorkspaceDownloadAppService.Downloadable file = entryId != null
                ? downloads.resolveEntry(sessionId, entryId)
                : downloads.resolve(sessionId, fileName);
        // 二进制流：不声明具体类型，避免浏览器把 .md / .json 当页面渲染
        response.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
        // attachment 强制下载；filename* 带 UTF-8 编码，中文文件名才不会乱码（RFC 5987）。
        // 同时保留 ASCII 的 filename 兜底，兼容不认 filename* 的老客户端。
        String encoded = URLEncoder.encode(file.fileName(), StandardCharsets.UTF_8).replace("+", "%20");
        response.setHeader("Content-Disposition",
                "attachment; filename=\"" + encoded + "\"; filename*=UTF-8''" + encoded);
        // 产物是生成结果而非公共资源：禁止中间层缓存，避免拿到上一个用户的同名文件
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        // 流式写出：不在本层做任何业务判断，路径安全性已由 AppService 保证
        downloads.write(file, response.getOutputStream());
    }
}
