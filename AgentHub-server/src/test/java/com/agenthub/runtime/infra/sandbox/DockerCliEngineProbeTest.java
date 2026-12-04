package com.agenthub.runtime.infra.sandbox;

import com.agenthub.runtime.infra.sandbox.DockerEngine.ProcessResult;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Docker CLI 探测失败分类单测：只验证本机常见错误文案归类，不启动真实 Docker。所属域：runtime 的 infra 单测。
 *
 * <p>分类口径与懒启动重试一致：超时、连接拒绝、管道 / 套接字不存在属于短暂失败，
 * 未安装、权限不足及其它未知错误属于明确失败。
 */
class DockerCliEngineProbeTest {

    /**
     * 探测超时：值得在本次懒启动里重试。
     */
    @Test
    void timeoutIsTransient() {
        ProcessResult result = new ProcessResult(-1, "", "", true);

        assertTrue(DockerCliEngine.classifyProbeFailure(result).retryable());
    }

    /**
     * 连接拒绝：引擎可能正在启动，值得重试。
     */
    @Test
    void connectionRefusedIsTransient() {
        ProcessResult result = new ProcessResult(1, "",
                "Cannot connect to the Docker daemon at unix:///var/run/docker.sock. "
                        + "Is the docker daemon running?", false);

        assertTrue(DockerCliEngine.classifyProbeFailure(result).retryable());
    }

    /**
     * Windows 命名管道尚不存在：Docker Desktop 启动过程中常见，值得重试。
     */
    @Test
    void windowsPipeMissingIsTransient() {
        ProcessResult result = new ProcessResult(1, "",
                "error during connect: open //./pipe/docker_engine: "
                        + "The system cannot find the file specified.", false);

        assertTrue(DockerCliEngine.classifyProbeFailure(result).retryable());
    }

    /**
     * Unix 套接字尚不存在：引擎可能正在启动，值得重试。
     */
    @Test
    void unixSocketMissingIsTransient() {
        ProcessResult result = new ProcessResult(1, "",
                "Cannot connect to the Docker daemon at unix:///var/run/docker.sock: "
                        + "no such file or directory", false);

        assertTrue(DockerCliEngine.classifyProbeFailure(result).retryable());
    }

    /**
     * 权限不足：重试不会获得权限，必须一次判定为明确失败。
     */
    @Test
    void permissionDeniedIsExplicit() {
        ProcessResult result = new ProcessResult(1, "",
                "permission denied while trying to connect to the Docker daemon socket", false);

        assertFalse(DockerCliEngine.classifyProbeFailure(result).retryable());
    }

    /**
     * 未知错误：不做猜测性重试，按明确失败交给上层降级或拒绝。
     */
    @Test
    void unknownErrorIsExplicit() {
        ProcessResult result = new ProcessResult(1, "", "unexpected docker failure", false);

        assertFalse(DockerCliEngine.classifyProbeFailure(result).retryable());
    }
}
