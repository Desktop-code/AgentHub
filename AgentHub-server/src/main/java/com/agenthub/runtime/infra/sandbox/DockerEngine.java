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
