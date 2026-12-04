package com.agenthub.runtime.infra.sandbox;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Locale;

/**
 * 运行沙箱参数。所属域：runtime 的 infra。对应 {@code agenthub.workspace.sandbox}。
 *
 * <p>只服务工作区运行沙箱，<b>不</b>用于知识库的 PHYSICAL / PUBLIC 隔离模式。
 * 这组配置决定「启动时选哪个后端、容器长什么样、多久回收」。
 */
@Data
@ConfigurationProperties(prefix = "agenthub.workspace.sandbox")
public class SandboxProperties {

    /** 平台允许的三种模式：auto / container / directory */
    public static final String MODE_AUTO = "auto";
    public static final String MODE_CONTAINER = "container";
    public static final String MODE_DIRECTORY = "directory";

    /**
     * 隔离模式：
     * <ul>
     *   <li>{@code auto}：启动探测 Docker，通了走容器，不通降目录并留可见标记；</li>
     *   <li>{@code container}：强制容器，探测失败则文件/执行工具直接失败，不静默降级；</li>
     *   <li>{@code directory}：始终走现有目录隔离，供没有 Docker 的开发机使用。</li>
     * </ul>
     */
    private String mode = MODE_AUTO;

    /** 平台指定镜像；模型不能选择镜像，也不能改启动参数 */
    private String image = "agenthub/sandbox:0.1.0";

    /** 工作区在容器内的固定挂载路径 */
    private String containerWorkdir = "/workspace";

    /** 启动时 Docker 探测超时；只探一次，不作为懒启动重试的预算 */
    private Duration probeTimeout = Duration.ofSeconds(5);

    /**
     * 懒启动探活的单次探测超时。短于启动探测：最多 3 次（含首次）加两次短间隔，
     * 最坏耗时也远小于现有工具调用时限，不能靠调大工具超时来掩盖探测。
     */
    private Duration lazyProbeTimeout = Duration.ofSeconds(2);

    /** 懒启动探活两次尝试之间的间隔；只用于短暂失败，明确失败不重试 */
    private Duration probeRetryInterval = Duration.ofMillis(200);

    /** 容器创建 + 执行代理就绪的总等待上限 */
    private Duration startupTimeout = Duration.ofSeconds(60);

    /** 单次执行命令的默认时限（工具不传时使用） */
    private Duration execTimeout = Duration.ofSeconds(30);

    /** 镜像缺失时拉取的上限 */
    private Duration pullTimeout = Duration.ofMinutes(2);

    /**
     * 容器空闲超时。默认 20 分钟，明显短于会话关闭延迟（1 小时）；
     * 超时只删容器，工作区文件保留，下次用到再懒启动并挂回同一目录。
     */
    private Duration idleTimeout = Duration.ofMinutes(20);

    /** 空闲清扫周期。默认 30 秒；测试可传更短周期 */
    private Duration idleSweepInterval = Duration.ofSeconds(30);

    /** CPU 上限（Docker --cpus） */
    private String cpus = "1.0";

    /** 内存上限（Docker --memory / --memory-swap） */
    private String memory = "512m";

    /** 进程数上限，防 fork 炸弹 */
    private int pidsLimit = 128;

    /** 容器内可写临时目录大小；根文件系统只读，写盘只落在 tmpfs 与挂载工作区 */
    private String tmpfsSize = "64m";

    /**
     * 可选的容器可写层磁盘上限（Docker --storage-opt size=...）。
     * 某些存储驱动不支持时创建会失败，本类会在失败后去掉该参数重试一次并记日志。
     */
    private String diskLimit = "";

    /**
     * @return 归一后的配置模式；无法识别时按 auto，避免配置写错把整个文件能力关死
     */
    public String normalizedMode() {
        String value = mode == null ? "" : mode.trim().toLowerCase(Locale.ROOT);
        if (MODE_CONTAINER.equals(value) || MODE_DIRECTORY.equals(value) || MODE_AUTO.equals(value)) {
            return value;
        }
        return MODE_AUTO;
    }

    /**
     * @return true 表示自动模式，允许运行中失败后降为目录隔离
     */
    public boolean autoMode() {
        return MODE_AUTO.equals(normalizedMode());
    }

    /**
     * @return true 表示强制容器模式，任何失败都必须让工具调用失败
     */
    public boolean forceContainer() {
        return MODE_CONTAINER.equals(normalizedMode());
    }

    /**
     * @return true 表示强制目录模式，完全不碰 Docker
     */
    public boolean forceDirectory() {
        return MODE_DIRECTORY.equals(normalizedMode());
    }
}
