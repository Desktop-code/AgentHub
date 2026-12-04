package com.agenthub.runtime.infra.sandbox;

import com.agenthub.runtime.domain.service.sandbox.SandboxCallMarker;
import com.agenthub.runtime.domain.service.sandbox.SandboxMode;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteMode;
import com.agenthub.runtime.infra.agentscope.BuiltinToolSchemas;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceCommandTool;
import com.agenthub.runtime.infra.agentscope.builtin.WorkspaceSandbox;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工作区命令工具：只经沙箱执行口在容器内跑命令。所属域：runtime 的 infra 单测。
 *
 * <p>放在 sandbox 包内是为了复用 {@link FakeDockerEngine}（模拟容器内执行代理），
 * 默认 {@code mvn test} 不需要本机 Docker。验收口径：
 * <ol>
 *   <li>容器后端：命令经执行口在容器内执行，退出码 / 输出回给模型，产物落在会话工作区，回执带【容器】；</li>
 *   <li>目录隔离、强制目录、自动降级、强制容器不可用：本次调用可见失败，且没有在宿主侧执行命令；</li>
 *   <li>越出工作区的路径与 shell 语法在参数阶段就被拒绝，连容器都不起；</li>
 *   <li>工具种子与 Java 注解同一口径，并且是按先查再改写成的幂等语句。</li>
 * </ol>
 */
class WorkspaceCommandToolTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void containerRunsCommandAndMarksContainer() throws Exception {
        Fixture fixture = fixture("auto", true);
        fixture.engine.execStdout = "hello\n";
        // 模拟容器内命令在挂载工作区留下产物：命令在容器里跑，文件落在同一份会话目录
        fixture.engine.execSideEffect = host -> writeQuietly(host.resolve("notes/out.txt"), "from container");

        String text = fixture.tool.run("echo hello", context());

        SandboxCallMarker.Scan scan = SandboxCallMarker.scan(text);
        assertTrue(scan.container(), "本次实际走容器后端，回执必须带【容器】标记");
        assertTrue(scan.clean().contains("退出码：0"), scan.clean());
        assertTrue(scan.clean().contains("hello"), scan.clean());
        assertTrue(scan.clean().contains("工作目录 /workspace"), scan.clean());

        // 只起一台容器，命令以参数数组交给执行代理（不经过 shell）
        assertEquals(1, fixture.engine.startCount());
        JsonNode request = lastRequest(fixture.engine);
        assertEquals("exec", request.path("op").asText());
        assertEquals(List.of("echo", "hello"), textList(request.path("command")));
        // 工作区挂载点就是会话目录：容器内写的文件在宿主同一份目录里
        assertEquals("from container",
                Files.readString(fixture.sessionRoot.resolve("notes/out.txt"), StandardCharsets.UTF_8));
    }

    @Test
    void nonZeroExitCodeIsStillReportedToTheModel() {
        Fixture fixture = fixture("auto", true);
        fixture.engine.execExitCode = 2;
        fixture.engine.execStdout = "";
        fixture.engine.execStderr = "boom";

        String text = fixture.tool.run("false", context());

        SandboxCallMarker.Scan scan = SandboxCallMarker.scan(text);
        assertTrue(scan.container());
        assertTrue(scan.clean().contains("退出码：2"), scan.clean());
        assertTrue(scan.clean().contains("boom"), scan.clean());
    }

    @Test
    void directoryModeFailsVisibleWithoutTouchingHost() {
        Fixture fixture = fixture("directory", false);

        String text = fixture.tool.run("touch pwned.txt", context());

        assertTrue(text.contains("当前不是容器隔离"), text);
        assertTrue(text.contains("目录隔离"), text);
        assertTrue(text.contains("命令未执行"), text);
        assertFalse(SandboxCallMarker.scan(text).container(), "目录隔离下的失败不能带【容器】");
        // 既不起容器，也不产生任何代理请求；宿主工作区没有命令的副作用
        assertEquals(0, fixture.engine.startCount());
        assertTrue(fixture.engine.requests().isEmpty());
        assertFalse(Files.exists(fixture.sessionRoot.resolve("pwned.txt")));
    }

    @Test
    void autoModeDegradeFailsAndNeverRunsOnHost() {
        Fixture fixture = fixture("auto", true);
        // 容器先起来过，随后 Docker 掉线：自动模式会降级，但命令没有目录版兜底
        assertEquals(SandboxMode.CONTAINER, fixture.facade.activeMode());
        fixture.engine.execFails = true;

        String text = fixture.tool.run("touch pwned.txt", context());

        assertTrue(text.contains("当前不是容器隔离"), text);
        assertTrue(text.contains("命令未执行"), text);
        assertFalse(SandboxCallMarker.scan(text).container());
        assertEquals(SandboxMode.DIRECTORY, fixture.facade.activeMode());
        // 只走容器执行口：失败次数取决于就绪等待窗口的重试，但全程没有宿主执行兜底
        assertTrue(fixture.engine.execErrorCount() >= 1, "命令只走容器执行口，且没有宿主本地执行兜底");
        assertFalse(Files.exists(fixture.sessionRoot.resolve("pwned.txt")));
    }

    @Test
    void forceContainerWithoutDockerFailsVisible() {
        Fixture fixture = fixture("container", false);

        String text = fixture.tool.run("echo hi", context());

        assertTrue(text.contains("当前不是容器隔离"), text);
        assertTrue(text.contains("命令未执行"), text);
        assertTrue(text.contains("沙箱不可用"), text);
        assertFalse(SandboxCallMarker.scan(text).container());
        assertEquals(0, fixture.engine.startCount());
        assertTrue(fixture.engine.requests().isEmpty());
    }

    @Test
    void pathTraversalAndOutsideAbsolutePathsAreRejectedBeforeExec() {
        Fixture fixture = fixture("auto", true);

        for (String command : List.of(
                "cat ../other-session/secret.txt",
                "cat a/../../escape.txt",
                "cat /etc/passwd",
                "cat /workspace/../escape.txt")) {
            String text = fixture.tool.run(command, context());
            assertTrue(text.startsWith("执行失败："), command + " → " + text);
            assertFalse(SandboxCallMarker.scan(text).container(), command);
        }

        // 参数阶段就拒绝：容器没起，也没有发出任何执行请求
        assertEquals(0, fixture.engine.startCount());
        assertTrue(fixture.engine.requests().isEmpty());
    }

    @Test
    void shellSyntaxIsRejectedInsteadOfSilentlyMisparsed() {
        Fixture fixture = fixture("auto", true);

        for (String command : List.of("ls | head", "echo hi > a.txt", "ls *.md", "echo $HOME")) {
            String text = fixture.tool.run(command, context());
            assertTrue(text.contains("不经过 shell"), command + " → " + text);
        }
        assertEquals(0, fixture.engine.startCount());
    }

    @Test
    void blankCommandIsRejected() {
        Fixture fixture = fixture("auto", true);

        assertTrue(fixture.tool.run("   ", context()).contains("command 不能为空"));
        assertTrue(fixture.tool.run(null, context()).contains("command 不能为空"));
        assertEquals(0, fixture.engine.startCount());
    }

    /**
     * 命令切分不经过 shell：引号内空格保留，空引号也算一个参数，未闭合直接拒绝。
     */
    @Test
    void commandIsSplitWithoutShell() {
        assertEquals(List.of("grep", "-n", "a b", "main.py"),
                WorkspaceCommandTool.parse("grep -n \"a b\" main.py"));
        assertEquals(List.of("python3", "-c", "print('x y')"),
                WorkspaceCommandTool.parse("python3 -c \"print('x y')\""));
        assertEquals(List.of("ls", "-la"), WorkspaceCommandTool.parse("  ls\n -la  "));
        assertEquals(List.of(""), WorkspaceCommandTool.parse("\"\""));
        assertThrows(IllegalArgumentException.class, () -> WorkspaceCommandTool.parse("echo '未闭合"));
    }

    /**
     * 种子与注解同一口径，并且是「先查再改」的幂等写法：重复执行不会插出第二行，也不会反复写同一行。
     */
    @Test
    void seedRowMatchesAnnotationAndIsIdempotent() throws Exception {
        Path seed = Path.of("..", "sql", "data-init.sql");
        assertTrue(Files.isRegularFile(seed), "种子文件缺失：" + seed.toAbsolutePath());
        String sql = Files.readString(seed, StandardCharsets.UTF_8);

        String schema = BuiltinToolSchemas.jsonOf(WorkspaceCommandTool.class, WorkspaceCommandTool.TOOL_NAME);
        // SQL 单引号字面量里把 " 写成 \"，比对时按同一形态还原
        String sqlSchema = schema.replace("\"", "\\\"");
        assertTrue(sql.contains(sqlSchema), "种子 input_schema_json 必须与 Java 注解生成结果逐字一致");
        assertTrue(sql.contains(WorkspaceCommandTool.DESCRIPTION), "工具管理备注必须与 @Tool 描述同一句");
        assertTrue(sql.contains("WHERE NOT EXISTS"), "种子必须按先查再写，避免重复插入");
        assertTrue(sql.contains("description <> '" + WorkspaceCommandTool.DESCRIPTION + "'"),
                "已存在时只在文案不一致时更新，保证可重复执行");
    }

    // ---------------- 高危命令拦截 ----------------

    /**
     * 直接高危程序与带路径写法都在进执行口之前被拒：命令未执行、没有容器请求、不打【容器】。
     *
     * <p>路径写法（/bin/rm）也要给出「该命令被禁止执行」，不能退化成路径错误，
     * 否则模型看到的是「路径不对」，会换个写法继续试。
     */
    @Test
    void dangerousProgramsAreRejectedBeforeExec() {
        Fixture fixture = fixture("auto", true);
        List<String[]> cases = List.of(
                new String[]{"rm -rf /workspace", "rm"},
                new String[]{"/bin/rm -rf /workspace", "rm"},
                new String[]{"./rm notes", "rm"},
                new String[]{"dd if=/dev/zero of=/workspace/x", "dd"},
                new String[]{"sudo ls", "sudo"},
                new String[]{"docker ps", "docker"},
                new String[]{"reboot", "reboot"},
                new String[]{"shutdown -h now", "shutdown"},
                new String[]{"mkfs.ext4 /dev/sda1", "mkfs.ext4"},
                new String[]{"kill -9 1", "kill"},
                new String[]{"mount /dev/sda1 /workspace/mnt", "mount"},
                new String[]{"busybox rm -rf /workspace", "rm"},
                new String[]{"toybox rm notes", "rm"});

        for (String[] item : cases) {
            String text = fixture.tool.run(item[0], context());
            assertTrue(text.contains("该命令被禁止执行：" + item[1]),
                    item[0] + " 应点名被拦程序 → " + text);
            assertTrue(text.contains("命令未执行"), text);
            assertFalse(SandboxCallMarker.scan(text).container(), item[0]);
        }
        // 全部在参数层被拦：容器没起，执行口一次都没被调用
        assertEquals(0, fixture.engine.startCount());
        assertTrue(fixture.engine.requests().isEmpty());
    }

    /**
     * 壳与包装器不能成为绕过口：{@code bash -c}、{@code env rm}、{@code nice -n 10 rm} 等都要被点名。
     */
    @Test
    void shellsAndWrappersCannotBypassTheBan() {
        Fixture fixture = fixture("auto", true);
        List<String[]> cases = List.of(
                new String[]{"bash -c \"ls\"", "bash"},
                new String[]{"sh -c \"rm -rf /workspace\"", "sh"},
                new String[]{"env rm -rf /workspace", "rm"},
                new String[]{"env FOO=1 rm -rf /workspace", "rm"},
                new String[]{"nice -n 10 rm -rf /workspace", "rm"},
                new String[]{"nohup bash -c \"ls\"", "bash"},
                new String[]{"timeout 5 rm -rf /workspace", "rm"},
                new String[]{"stdbuf -oL rm notes", "rm"},
                new String[]{"ionice -c3 rm notes", "rm"},
                new String[]{"setsid rm notes", "rm"},
                new String[]{"watch -n 1 rm notes", "rm"},
                new String[]{"xargs rm", "rm"},
                new String[]{"busybox sh -c \"ls\"", "sh"},
                new String[]{"env -S \"rm -rf /workspace\"", "env -S"},
                // 把整段命令包成一个参数：真实程序藏在字符串里，同样不放行
                new String[]{"watch \"rm -rf /workspace\"", "rm -rf /workspace"},
                new String[]{"timeout 5 \"rm -rf /workspace\"", "rm -rf /workspace"});

        for (String[] item : cases) {
            String text = fixture.tool.run(item[0], context());
            assertTrue(text.contains("该命令被禁止执行：" + item[1]),
                    item[0] + " 应点名被拦程序 → " + text);
            assertFalse(SandboxCallMarker.scan(text).container(), item[0]);
        }
        assertEquals(0, fixture.engine.startCount());
        assertTrue(fixture.engine.requests().isEmpty());
    }

    /**
     * 包装器嵌套过深按可疑处理：既不无限递归，也不放行。
     */
    @Test
    void deeplyNestedWrappersAreRejected() {
        Fixture fixture = fixture("auto", true);
        String text = fixture.tool.run(
                "env env env env env env env env rm -rf /workspace", context());

        assertTrue(text.contains("该命令被禁止执行"), text);
        assertTrue(text.contains("嵌套层数过多"), text);
        assertEquals(0, fixture.engine.startCount());
        assertTrue(fixture.engine.requests().isEmpty());
    }

    /**
     * find 的破坏动作藏在参数里：-delete 与 -exec 起的子程序同样要拦。
     */
    @Test
    void findDeleteAndExecAreRejected() {
        Fixture fixture = fixture("auto", true);

        String deleted = fixture.tool.run("find /workspace -delete", context());
        assertTrue(deleted.contains("该命令被禁止执行：find -delete"), deleted);

        String exec = fixture.tool.run("find /workspace -name \"*.log\" -exec rm -rf {} +", context());
        assertTrue(exec.contains("该命令被禁止执行：rm"), exec);

        // 普通筛选不受影响：仍走到执行口
        String plain = fixture.tool.run("find /workspace -name \"*.md\"", context());
        assertFalse(plain.contains("该命令被禁止执行"), plain);
        assertEquals(1, fixture.engine.startCount());
    }

    /**
     * chmod 只在授予 setuid / setgid 时拒绝；普通改权限照常放行到执行口。
     */
    @Test
    void chmodSetIdIsRejectedButNormalModePasses() {
        Fixture fixture = fixture("auto", true);

        for (String command : List.of(
                "chmod 4755 notes/run.sh",
                "chmod 2755 notes/run.sh",
                "chmod 6755 notes/run.sh",
                "chmod u+s notes/run.sh",
                "chmod g+s notes/run.sh",
                "chmod a+s notes/run.sh",
                "chmod +s notes/run.sh")) {
            String text = fixture.tool.run(command, context());
            assertTrue(text.contains("该命令被禁止执行：chmod"), command + " → " + text);
            assertTrue(text.contains("setuid"), text);
        }
        // 被拦的 7 次没有一次进执行口
        assertEquals(0, fixture.engine.startCount());
        assertTrue(fixture.engine.requests().isEmpty());

        // 普通权限位不受影响：仍走到执行口（是否真的改成功由容器决定，本层不拦）
        String allowed = fixture.tool.run("chmod 755 notes/run.sh", context());
        assertFalse(allowed.contains("该命令被禁止执行"), allowed);
        assertEquals(1, fixture.engine.startCount());
        assertEquals(List.of("chmod", "755", "notes/run.sh"), textList(lastRequest(fixture.engine).path("command")));
    }

    /**
     * 放行的命令保持原样：ls 与「用解释器写文件」仍走执行口，并按原规则打【容器】。
     */
    @Test
    void safeCommandsStillReachTheExecPort() throws Exception {
        Fixture fixture = fixture("auto", true);
        fixture.engine.execStdout = "ok\n";
        fixture.engine.execSideEffect = host -> writeQuietly(host.resolve("hello-cmd.txt"), "ok\n");

        String listed = fixture.tool.run("ls -la", context());
        assertTrue(SandboxCallMarker.scan(listed).container(), listed);

        String written = fixture.tool.run(
                "python3 -c \"open('/workspace/hello-cmd.txt','w').write('ok')\"", context());
        assertTrue(SandboxCallMarker.scan(written).container(), written);
        // 解释器入口不拦：argv 原样交给执行口（脚本正文不被平台审查）
        assertEquals(List.of("python3", "-c", "open('/workspace/hello-cmd.txt','w').write('ok')"),
                textList(lastRequest(fixture.engine).path("command")));
        assertEquals("ok\n",
                Files.readString(fixture.sessionRoot.resolve("hello-cmd.txt"), StandardCharsets.UTF_8));
    }

    /**
     * 目录隔离仍用原口径：即使命令本身高危，也先说「当前不是容器隔离」，本刀不改这段。
     */
    @Test
    void directoryModeKeepsNotContainerWordingForDangerousCommand() {
        Fixture fixture = fixture("directory", false);

        String text = fixture.tool.run("rm -rf /workspace", context());

        assertTrue(text.contains("当前不是容器隔离"), text);
        assertTrue(text.contains("命令未执行"), text);
        assertFalse(text.contains("该命令被禁止执行"), "目录隔离口径不应被拦截文案替换");
        assertEquals(0, fixture.engine.startCount());
    }

    /**
     * 启动时 Docker 不可用、随后恢复：新会话第一次命令在懒启动时重新探活并走容器。
     */
    @Test
    void newSessionAfterStartupFailureReprobesAndRunsInContainer() {
        Fixture fixture = fixture("auto", false);
        fixture.engine.probeAvailable = true;
        fixture.engine.execStdout = "ok\n";

        String text = fixture.tool.run("ls -la", context());

        assertTrue(SandboxCallMarker.scan(text).container(), text);
        assertTrue(text.contains("命令已在会话沙箱容器内执行"), text);
        assertEquals(1, fixture.engine.startCount());
    }

    /**
     * 自动模式已落定为目录的会话：Docker 恢复后也不再探活、不翻成容器，命令仍拒绝。
     */
    @Test
    void directorySessionDoesNotFlipAfterDockerRecovers() {
        Fixture fixture = fixture("auto", false);
        // 先用文件工具让本会话固定为目录
        fixture.facade.write("trial-42", "a.txt", "x".getBytes(StandardCharsets.UTF_8),
                WorkspaceWriteMode.OVERWRITE, 1024);
        int probes = fixture.engine.probeCount();

        fixture.engine.probeAvailable = true;
        String text = fixture.tool.run("ls -la", context());

        assertTrue(text.contains("当前不是容器隔离"), text);
        assertTrue(text.contains("命令未执行"), text);
        assertFalse(SandboxCallMarker.scan(text).container());
        assertEquals(probes, fixture.engine.probeCount(), "已固定目录的会话不应再探活");
        assertEquals(0, fixture.engine.startCount());
    }

    // ---------------- 夹具 ----------------

    /**
     * 装配一套「假 Docker 引擎 + 真门面 + 命令工具」的运行环境。
     *
     * @param mode        沙箱配置模式 auto / container / directory
     * @param dockerReady 启动探测是否通过
     * @return 一组可断言的门面、引擎与会话工作区
     */
    private Fixture fixture(String mode, boolean dockerReady) {
        FakeDockerEngine engine = new FakeDockerEngine();
        engine.probeAvailable = dockerReady;
        SandboxProperties properties = new SandboxProperties();
        properties.setMode(mode);
        properties.setStartupTimeout(java.time.Duration.ofSeconds(2));
        WorkspaceSandbox sandbox = new WorkspaceSandbox(tempDir.toString());
        SandboxRuntimeState runtime = new SandboxRuntimeState(properties, engine);
        runtime.initialize();
        SandboxContainers containers = new SandboxContainers(engine, properties, runtime,
                System::currentTimeMillis, false);
        ContainerSandboxBackend container = new ContainerSandboxBackend(containers, new ObjectMapper());
        WorkspaceSandboxFacade facade = new DefaultWorkspaceSandboxFacade(
                sandbox, new DirectorySandboxBackend(), container, runtime, properties);
        return new Fixture(engine, facade, new WorkspaceCommandTool(facade), sandbox.sessionRoot("trial-42"));
    }

    private static RuntimeContext context() {
        return RuntimeContext.builder().sessionId("trial-42").build();
    }

    private static JsonNode lastRequest(FakeDockerEngine engine) {
        List<JsonNode> requests = engine.requests();
        assertFalse(requests.isEmpty(), "执行口应收到至少一次代理请求");
        return requests.get(requests.size() - 1);
    }

    private static List<String> textList(JsonNode array) {
        List<String> values = new ArrayList<>();
        if (array != null && array.isArray()) {
            for (JsonNode node : array) {
                values.add(node.asText());
            }
        }
        return values;
    }

    private static void writeQuietly(Path target, String content) {
        try {
            Files.createDirectories(target.getParent());
            Files.writeString(target, content, StandardCharsets.UTF_8);
        } catch (java.io.IOException ex) {
            throw new IllegalStateException("测试夹具写文件失败：" + target, ex);
        }
    }

    /**
     * 一组假引擎 + 门面 + 工具 + 会话工作区根，避免每个用例重复装配。
     */
    private record Fixture(FakeDockerEngine engine, WorkspaceSandboxFacade facade,
                           WorkspaceCommandTool tool, Path sessionRoot) {
    }
}
