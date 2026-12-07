package com.agenthub.runtime.infra.sandbox;

import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 工作区容量与上交等待限额。所属域：runtime 的 infra。对应 {@code agenthub.workspace.limits}。
 *
 * <p>默认单文件 4MB；单沙箱 64MB；单会话长期目录 256MB。
 * 写入、上传、解压、播种、上交共用这一份，不在门面、文件工具、播种器各写一套硬编码。
 * 超限必须返回明确中文错误，不能静默截断。
 *
 * <p>会话总容量是「防多路各自写满再一齐上交打爆父级」的主防线；
 * 定时扫盘只做兜底回收，不靠它兜限额。
 */
@Data
@ConfigurationProperties(prefix = "agenthub.workspace.limits")
public class WorkspaceLimitsProperties {

    /** 默认单文件字节上限：与门面接口同源（4MB），配置只为覆盖 */
    public static final long DEFAULT_MAX_FILE_BYTES = WorkspaceSandboxFacade.DEFAULT_MAX_FILE_BYTES;
    /** 默认单沙箱字节上限：64MB；只算当前运行 / 线路沙箱，不把会话长期目录算进来 */
    public static final long DEFAULT_MAX_SANDBOX_BYTES = 64L * 1024 * 1024;
    /** 默认单会话长期目录字节上限：256MB；上交、播种后累计不能超过 */
    public static final long DEFAULT_MAX_SESSION_BYTES = 256L * 1024 * 1024;
    /** 上交收尾时观察内层终态的短窗口：默认 15 秒；只做分段等待与日志节流，不把长跑内层打成失败 */
    public static final long DEFAULT_HANDOVER_WAIT_MS = 15_000L;
    /** 半截暂存目录的保留时长：默认 30 分钟；超过即视为孤儿并清理 */
    public static final long DEFAULT_STAGING_TTL_MINUTES = 30L;

    /** 单文件字节上限；≤0 时回落到默认值，避免配置写 0 把文件能力关死 */
    private long maxFileBytes = DEFAULT_MAX_FILE_BYTES;

    /** 单沙箱字节上限；≤0 时回落到默认值 */
    private long maxSandboxBytes = DEFAULT_MAX_SANDBOX_BYTES;

    /** 单会话长期目录字节上限；≤0 时回落到默认值 */
    private long maxSessionBytes = DEFAULT_MAX_SESSION_BYTES;

    /** 上交收尾时观察内层终态的短窗口毫秒数；≤0 时回落到默认值；窗口到点只继续等，不判失败 */
    private long handoverChildWaitMs = DEFAULT_HANDOVER_WAIT_MS;

    /** 半截暂存目录 TTL（分钟）；≤0 时回落到默认值 */
    private long handoverStagingTtlMinutes = DEFAULT_STAGING_TTL_MINUTES;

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

    /**
     * @return 生效的单会话长期目录上限
     */
    public long effectiveMaxSessionBytes() {
        return maxSessionBytes > 0 ? maxSessionBytes : DEFAULT_MAX_SESSION_BYTES;
    }

    /**
     * 上交收尾的观察窗口。仅用于分段轮询与日志节流；
     * 内层合法长跑时调用方会继续等待，不把窗口到点当失败。
     *
     * @return 生效的观察窗口毫秒数，恒大于 0
     */
    public long effectiveHandoverChildWaitMs() {
        return handoverChildWaitMs > 0 ? handoverChildWaitMs : DEFAULT_HANDOVER_WAIT_MS;
    }

    /**
     * @return 生效的暂存 TTL（分钟），恒大于 0
     */
    public long effectiveStagingTtlMinutes() {
        return handoverStagingTtlMinutes > 0 ? handoverStagingTtlMinutes : DEFAULT_STAGING_TTL_MINUTES;
    }
}
