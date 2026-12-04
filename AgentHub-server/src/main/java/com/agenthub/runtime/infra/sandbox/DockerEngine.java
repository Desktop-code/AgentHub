package com.agenthub.runtime.infra.sandbox;

import java.time.Duration;
import java.util.List;

/**
 * Docker 客户端薄抽象。所属域：runtime 的 infra。
 *
 * <p><b>只允许容器后端与容器池调用</b>，业务工具不得直接依赖本接口。
 * 抽出接口是为了让默认单测用假实现覆盖生命周期，不把 {@code mvn test} 绑死在本机
 * 必须有 Docker。
 */
public interface DockerEngine {

    /**
     * 探测本机 Docker 是否可用。
     *
     * @param timeout 超时
     * @return true 表示引擎应答正常
     */
    boolean probe(Duration timeout);

    /**
     * 探测本机 Docker 并给出失败分类。默认实现把任意失败都当明确失败，兼容只实现
     * {@link #probe(Duration)} 的测试替身；真实 CLI 引擎会覆盖它区分超时 / 连接暂不可用。
     *
     * @param timeout 单次探测超时
     * @return 可用、可重试的短暂失败或不可重试的明确失败
     */
    default ProbeResult probeDetailed(Duration timeout) {
        try {
            return probe(timeout) ? ProbeResult.ready() : ProbeResult.explicitFailure("Docker 不可用");
        } catch (RuntimeException ex) {
            return ProbeResult.explicitFailure(ex.getMessage());
        }
    }

    /**
     * @param image   镜像名（含 tag）
     * @param timeout 超时
     * @return true 表示本地已有该镜像
     */
    boolean imageExists(String image, Duration timeout);

    /**
     * 拉取指定版本镜像。
     *
     * @param image   镜像名
     * @param timeout 超时
     */
    void pullImage(String image, Duration timeout);

    /**
     * 创建并后台启动容器。
     *
     * @param runArgs 以 {@code run} 开头的参数（不含 docker 可执行文件本身）
     * @param timeout 超时
     * @return 容器 ID
     */
    String startContainer(List<String> runArgs, Duration timeout);

    /**
     * @param name    容器名
     * @param timeout 超时
     * @return true 表示容器处于 running
     */
    boolean isRunning(String name, Duration timeout);

    /**
     * 强制删除容器；不存在时也视为成功。
     *
     * @param name    容器名
     * @param timeout 超时
     */
    void remove(String name, Duration timeout);

    /**
     * 列出本平台拉起的沙箱容器 ID（按统一标签过滤）。
     *
     * @param timeout 超时
     * @return 容器 ID 列表
     */
    List<String> listSandboxContainerIds(Duration timeout);

    /**
     * 在已运行容器内执行一次执行代理请求。
     *
     * @param container 容器名
     * @param payload   发给容器内执行代理的 JSON
     * @param timeout   超时
     * @return 进程结果（标准输出是代理的 JSON 响应）
     */
    ProcessResult exec(String container, String payload, Duration timeout);

    /**
     * 一次 Docker 探测的结果，带失败分类。
     *
     * <p>分类只影响「懒启动这一次调用里要不要再试」，不影响是否降级：短暂失败最多重试到上限，
     * 明确失败（未安装、权限不足等）立即按原规则降级或拒绝，避免无限重试。
     *
     * @param available  引擎是否应答正常
     * @param retryable  失败是否值得在本次懒启动里再试
     * @param detail     失败原因（只进日志，不含密钥与正文）
     */
    record ProbeResult(boolean available, boolean retryable, String detail) {

        /**
         * @return 探测通过
         */
        public static ProbeResult ready() {
            return new ProbeResult(true, false, "");
        }

        /**
         * @param detail 失败原因
         * @return 可重试的短暂失败（超时、连接暂不可用等）
         */
        public static ProbeResult transientFailure(String detail) {
            return new ProbeResult(false, true, detail);
        }

        /**
         * @param detail 失败原因
         * @return 不可重试的明确失败（未安装、权限不足等）
         */
        public static ProbeResult explicitFailure(String detail) {
            return new ProbeResult(false, false, detail);
        }
    }

    /**
     * 一次外部进程调用的结果。
     *
     * @param exitCode 退出码；-1 表示进程未正常返回
     * @param stdout   标准输出
     * @param stderr   标准错误
     * @param timedOut 是否超时被终止
     */
    record ProcessResult(int exitCode, String stdout, String stderr, boolean timedOut) {

        /**
         * @return true 表示命令正常退出
         */
        public boolean succeeded() {
            return !timedOut && exitCode == 0;
        }
    }
}
