package com.agenthub.runtime.infra.sandbox;

import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 工作区单文件 / 单沙箱限额。所属域：runtime 的 infra。对应 {@code agenthub.workspace.limits}。
 *
 * <p>默认单文件 4MB，与文件工具既有上限对齐；单沙箱默认 64MB。写入、上传、播种共用这一份，
 * 不在门面、文件工具、播种器各写一套硬编码。超限必须返回明确中文错误，不能静默截断。
 */
@Data
@ConfigurationProperties(prefix = "agenthub.workspace.limits")
public class WorkspaceLimitsProperties {

    /** 默认单文件字节上限：与门面接口同源（4MB），配置只为覆盖 */
    public static final long DEFAULT_MAX_FILE_BYTES = WorkspaceSandboxFacade.DEFAULT_MAX_FILE_BYTES;
    /** 默认单沙箱字节上限：64MB；只算当前运行 / 线路沙箱，不把会话长期目录算进来 */
    public static final long DEFAULT_MAX_SANDBOX_BYTES = 64L * 1024 * 1024;

    /** 单文件字节上限；≤0 时回落到默认值，避免配置写 0 把文件能力关死 */
    private long maxFileBytes = DEFAULT_MAX_FILE_BYTES;

    /** 单沙箱字节上限；≤0 时回落到默认值 */
    private long maxSandboxBytes = DEFAULT_MAX_SANDBOX_BYTES;

    /**
     * @return 生效的单文件上限
     */
    public long effectiveMaxFileBytes() {
        return maxFileBytes > 0 ? maxFileBytes : DEFAULT_MAX_FILE_BYTES;
    }

    /**
     * @return 生效的单沙箱上限
     */
    public long effectiveMaxSandboxBytes() {
        return maxSandboxBytes > 0 ? maxSandboxBytes : DEFAULT_MAX_SANDBOX_BYTES;
    }
}
