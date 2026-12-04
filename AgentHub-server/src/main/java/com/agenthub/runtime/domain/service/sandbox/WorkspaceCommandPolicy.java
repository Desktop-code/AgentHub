package com.agenthub.runtime.domain.service.sandbox;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 工作区命令的平台放行策略：按参数列表判断「真正要跑的是哪个程序」。所属域：runtime 的 domain。
 *
 * <p><b>为什么放在 domain</b>：这是平台安全口径（哪些程序一律不许在会话沙箱里跑），
 * 不是某个工具的展示细节。凡走沙箱执行口的工具都必须复用这份名单，不能各写一份。
 *
 * <p><b>为什么不做成配置项 / 管理页</b>：名单一旦可以关闭，改一行 yml 就能把「不许 rm -rf」
 * 变成「可以 rm -rf」。这里固定写在代码里，变更须评审并补单测。
 *
 * <p><b>判断方式</b>：只看 argv，不匹配整行字符串。程序名取参数的最后一段
 * （{@code rm}、{@code /bin/rm}、{@code ./rm} 等价），因为容器是 Linux，大小写敏感；
 * 遇到包装器（{@code env} / {@code nice} / {@code timeout} …）与 applet 运行器
 * （{@code busybox} / {@code toybox}）时继续看它后面真正要跑的程序，带深度上限防死循环。
 *
 * <p><b>不审查什么</b>：解释器脚本正文（{@code python3 -c}、{@code node -e} 里的代码）不做静态分析。
 * 解释器本身仍可能在容器内删文件，这是残余风险，所以本策略只拦「程序入口」明确高危的调用，
 * 不假装能审脚本，也因此不禁掉解释器。
 *
 * <p>线程安全：纯静态、无状态，可在任意线程并发调用。
 */
public final class WorkspaceCommandPolicy {

    /**
     * 包装器：它们本身不干活，真正要跑的程序在参数后面。
     * <p>
     * 漏掉任何一个都等于留一条绕过口（{@code env rm} 就是最典型的一条）。
     */
    private static final Set<String> WRAPPERS = Set.of(
            "env", "nice", "nohup", "stdbuf", "timeout", "ionice", "setsid", "watch", "xargs");

    /** applet 运行器：下一个位置参数是 applet 名，等价于直接跑该 applet */
    private static final Set<String> APPLET_RUNNERS = Set.of("busybox", "toybox");

    /**
     * shell 与常见壳方言：全部拒绝。
     * <p>
     * 现有「不经过 shell」只在平台侧成立；模型若自己起一个壳，就能把任意脚本串起来，
     * 于是「不经过 shell」这条约定必须在程序名这一层被钉死。
     */
    private static final Set<String> SHELLS = Set.of(
            "sh", "bash", "dash", "ash", "zsh", "csh", "tcsh", "fish", "ksh");

    /**
     * 一律拒绝的程序：破坏性删除与磁盘、关机与系统、提权与逃逸、批量杀进程。
     * <p>
     * {@code mkfs.*} 由前缀判断补齐（mkfs.ext4 / mkfs.xfs / …）。
     */
    private static final Set<String> FORBIDDEN = Set.of(
            // 破坏性删除与磁盘
            "rm", "rmdir", "unlink", "shred", "wipe", "dd",
            "mkfs", "mke2fs", "mkswap", "fdisk", "parted", "gdisk", "wipefs", "blkdiscard",
            // 关机与系统
            "reboot", "shutdown", "halt", "poweroff", "systemctl",
            "mount", "umount", "losetup", "swapon", "swapoff",
            "insmod", "rmmod", "modprobe", "sysctl", "iptables", "ip6tables", "nft",
            // 提权与容器逃逸
            "sudo", "su", "doas", "pkexec", "chroot", "unshare", "nsenter", "setcap",
            "docker", "nerdctl", "podman", "ctr", "kubectl", "runc",
            // 批量杀进程
            "kill", "killall", "pkill");

    /**
     * 各包装器里「需要一个独立参数」的选项。
     * <p>
     * 不列出来的后果很具体：{@code nice -n 10 rm -rf /} 会把 {@code 10} 当成程序，
     * 于是 {@code rm} 被当成普通参数放过。表里没有的组合按「不占参数」处理，
     * 保守方向是让下一个 token 更早被当成程序来检查。
     */
    private static final Map<String, Set<String>> WRAPPER_OPTIONS_WITH_ARG = Map.of(
            "env", Set.of("-u", "--unset", "-C", "--chdir"),
            "nice", Set.of("-n", "--adjustment"),
            "ionice", Set.of("-c", "-n", "-p", "-P", "-u",
                    "--class", "--classdata", "--pid", "--pgid", "--uid"),
            "stdbuf", Set.of("-i", "-o", "-e", "--input", "--output", "--error"),
            "timeout", Set.of("-s", "--signal", "-k", "--kill-after"),
            "watch", Set.of("-n", "--interval"),
            "xargs", Set.of("-I", "-n", "-P", "-L", "-s", "-d", "-E", "-a", "--eof",
                    "--arg-file", "--delimiter", "--max-args", "--max-procs",
                    "--max-lines", "--max-chars"));

    /**
     * 包装器 / applet 递归展开的深度上限。
     * <p>
     * 正常命令最多叠两三层；超过上限只可能是刻意构造的绕过串，
     * 这时按可疑处理而不是继续递归，避免构造死循环的输入拖垮调用。
     */
    private static final int MAX_WRAPPER_DEPTH = 6;

    private WorkspaceCommandPolicy() {
    }

    /**
     * 按参数列表判定是否放行。
     *
     * @param argv 已按「无 shell」规则拆好的参数数组，可空
     * @return 拒绝结果（被拦程序名 + 原因）；放行时返回 {@code null}
     */
    public static Rejection screen(List<String> argv) {
        if (argv == null || argv.isEmpty()) {
            return null;
        }
        return screenAt(argv, 0, 0);
    }

    /**
     * 从 {@code from} 起找到真正要跑的程序并判定。
     *
     * @param argv  参数数组
     * @param from  本次开始查找的下标（包装器 / applet 之后）
     * @param depth 已展开的包装器层数
     * @return 拒绝结果；放行时 null
     */
    private static Rejection screenAt(List<String> argv, int from, int depth) {
        // 深度兜底：busybox busybox … 这类构造不能把递归拖成死循环
        if (depth > MAX_WRAPPER_DEPTH) {
            int index = Math.min(Math.max(from, 0), argv.size() - 1);
            return new Rejection(programName(argv.get(index)), "包装器嵌套层数过多，无法确认实际执行的程序");
        }
        int programIndex = firstNonOption(argv, from);
        if (programIndex < 0) {
            // 只剩选项（如 busybox --list、nice 单独调用）：没有要跑的外部程序，交给执行环境报用法
            return null;
        }
        String rawToken = argv.get(programIndex);
        // 整个参数被引号包成「一整段命令」时（watch 'rm notes'、timeout 5 "rm -rf /"），
        // 真实程序藏在字符串里，无法再按参数展开；按不可审查处理，而不是放过
        if (containsWhitespace(rawToken)) {
            return new Rejection(rawToken.trim(), "把一整段命令当作字符串执行，无法按参数审查");
        }
        String program = programName(rawToken);
        if (program.isEmpty()) {
            return null;
        }

        Rejection direct = directVerdict(program);
        if (direct != null) {
            return direct;
        }

        // busybox rm / toybox sh：把 applet 当成程序再判一次
        if (APPLET_RUNNERS.contains(program)) {
            return screenAt(argv, programIndex + 1, depth + 1);
        }

        // env rm / nice rm / timeout 5 rm：跳过包装器自身的选项，递归看它真正要跑的程序
        if (WRAPPERS.contains(program)) {
            if (depth >= MAX_WRAPPER_DEPTH) {
                return new Rejection(program, "包装器嵌套层数过多，无法确认实际执行的程序");
            }
            // env -S 会把一段字符串重新拆成命令行（等价于内联脚本），无法按参数审查
            if ("env".equals(program) && hasSplitString(argv, programIndex)) {
                return new Rejection("env -S", "会把一段字符串重新拆成命令行执行，无法按参数审查");
            }
            int target = wrapperTarget(argv, programIndex, program);
            if (target < 0) {
                return null;
            }
            return screenAt(argv, target, depth + 1);
        }

        // chmod 本身放行，只拦「加 setuid / setgid 位」的用法
        if ("chmod".equals(program)) {
            return chmodSetIdVerdict(argv, programIndex);
        }

        // find 的程序名本身无害，但 -delete 直接删文件、-exec 起子进程，必须再看一层参数
        if ("find".equals(program)) {
            return findVerdict(argv, programIndex, depth);
        }
        return null;
    }

    /**
     * find 的参数里藏着真正的破坏动作：{@code -delete} 与 {@code -exec/-execdir/-ok/-okdir}。
     *
     * @param argv         参数数组
     * @param programIndex find 的下标
     * @param depth        已展开层数（-exec 后面还要再判程序）
     * @return 拒绝结果；只是普通筛选条件时 null
     */
    private static Rejection findVerdict(List<String> argv, int programIndex, int depth) {
        for (int i = programIndex + 1; i < argv.size(); i++) {
            String token = argv.get(i);
            if ("-delete".equals(token)) {
                return new Rejection("find -delete", "会直接删除匹配到的文件，属于破坏性删除");
            }
            if ("-exec".equals(token) || "-execdir".equals(token)
                    || "-ok".equals(token) || "-okdir".equals(token)) {
                if (i + 1 >= argv.size()) {
                    return null;
                }
                // -exec 后面第一个位置参数就是要起的程序，按同一份名单再判一次
                return screenAt(argv, i + 1, depth + 1);
            }
        }
        return null;
    }

    /**
     * 程序入口的直接判定：壳与高危程序。
     *
     * @param program 已归一的程序名（无路径、原样大小写）
     * @return 拒绝结果；放行时 null
     */
    private static Rejection directVerdict(String program) {
        if (SHELLS.contains(program)) {
            return new Rejection(program, "不允许在会话内启动 shell，避免绕过命令审查");
        }
        if (FORBIDDEN.contains(program) || program.startsWith("mkfs.")) {
            return new Rejection(program,
                    "属于破坏性删除、格式化、关机、提权或逃逸类高危命令，不在会话沙箱内执行");
        }
        return null;
    }

    /**
     * 判定 chmod 是否在授予 setuid / setgid。
     *
     * @param argv         参数数组
     * @param programIndex chmod 的下标
     * @return 拒绝结果；没授位（含 {@code chmod -s} 这类移除操作）时 null
     */
    private static Rejection chmodSetIdVerdict(List<String> argv, int programIndex) {
        for (int i = programIndex + 1; i < argv.size(); i++) {
            String token = argv.get(i);
            // chmod 自己的选项（-R、--reference=…）不是模式；模式一定是位置参数
            if (isOption(token)) {
                continue;
            }
            if (grantsSetId(token)) {
                return new Rejection("chmod " + token, "不允许给文件加 setuid / setgid 位");
            }
        }
        return null;
    }

    /**
     * 判断一个权限模式是否授予 setuid / setgid。
     *
     * <p>数字模式看末三位之前的位（4=setuid、2=setgid、6=两者）；符号模式看
     * {@code +} / {@code =} 之后是否出现 {@code s}。{@code chmod -s} 是移除，放行。
     *
     * @param mode 单个权限模式参数
     * @return true 表示会授予 setuid / setgid
     */
    private static boolean grantsSetId(String mode) {
        if (mode.matches("[0-7]{1,5}")) {
            for (int i = 0; i < mode.length() - 3; i++) {
                char digit = mode.charAt(i);
                if (digit == '4' || digit == '2' || digit == '6') {
                    return true;
                }
            }
            return false;
        }
        for (String clause : mode.split(",")) {
            int plus = clause.indexOf('+');
            int equal = clause.indexOf('=');
            int sign = plus < 0 ? equal : equal < 0 ? plus : Math.min(plus, equal);
            if (sign < 0) {
                continue;
            }
            if (clause.indexOf('s', sign) > sign) {
                return true;
            }
        }
        return false;
    }

    /**
     * env 的选项区是否出现 {@code -S} / {@code --split-string}。
     *
     * @param argv         参数数组
     * @param programIndex env 的下标
     * @return true 表示带内联命令串
     */
    private static boolean hasSplitString(List<String> argv, int programIndex) {
        for (int i = programIndex + 1; i < argv.size() && isOption(argv.get(i)); i++) {
            String token = argv.get(i);
            if (token.startsWith("-S") || token.startsWith("--split-string")) {
                return true;
            }
        }
        return false;
    }

    /**
     * 找出包装器后面真正要跑的程序下标。
     *
     * <p>跳过包装器自己的选项及需要独立参数的选项值；{@code env} 额外跳过
     * {@code KEY=VALUE} 赋值；{@code timeout} 的第一个位置参数是时限而不是程序。
     *
     * @param argv         参数数组
     * @param programIndex 包装器下标
     * @param program      包装器程序名
     * @return 目标程序下标；只有包装器本身时 -1
     */
    private static int wrapperTarget(List<String> argv, int programIndex, String program) {
        int i = programIndex + 1;
        while (i < argv.size()) {
            String token = argv.get(i);
            if ("--".equals(token)) {
                i++;
                break;
            }
            if (!isOption(token)) {
                if ("env".equals(program) && isAssignment(token)) {
                    i++;
                    continue;
                }
                break;
            }
            i += 1 + separateArgCount(program, token);
        }
        if (i >= argv.size()) {
            return -1;
        }
        // timeout DURATION COMMAND：第一个位置参数是时限，跳过后再看程序
        if ("timeout".equals(program)) {
            i++;
            while (i < argv.size() && isOption(argv.get(i))) {
                i += 1 + separateArgCount(program, argv.get(i));
            }
        }
        return i < argv.size() ? i : -1;
    }

    /**
     * 某个选项是否还额外占用下一个参数。
     *
     * @param program 包装器程序名
     * @param token   当前选项 token
     * @return 占用的后续参数个数（0 或 1）
     */
    private static int separateArgCount(String program, String token) {
        Set<String> withArg = WRAPPER_OPTIONS_WITH_ARG.get(program);
        if (withArg == null) {
            return 0;
        }
        if (token.startsWith("--")) {
            // --opt=value 值已附带；--opt value 才占下一个参数
            return token.indexOf('=') >= 0 ? 0 : (withArg.contains(token) ? 1 : 0);
        }
        // 短选项：-n 8 占下一个参数；-n8 / -oL / -abc 视为值已附带或组合选项
        if (token.length() > 2) {
            return 0;
        }
        return withArg.contains(token) ? 1 : 0;
    }

    /**
     * 从 {@code from} 起找第一个位置参数，跳过前置选项与 {@code --}。
     *
     * @param argv 参数数组
     * @param from 开始下标
     * @return 位置参数下标；没有则 -1
     */
    private static int firstNonOption(List<String> argv, int from) {
        for (int i = Math.max(from, 0); i < argv.size(); i++) {
            String token = argv.get(i);
            if ("--".equals(token)) {
                return i + 1 < argv.size() ? i + 1 : -1;
            }
            if (!isOption(token)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 是否形如选项（{@code -x} / {@code --xxx}）。单独的 {@code -} 视为位置参数（stdin 占位）。
     *
     * @param token 参数
     * @return true 表示选项
     */
    private static boolean isOption(String token) {
        return token != null && token.length() > 1 && token.charAt(0) == '-';
    }

    /**
     * 是否是 {@code KEY=VALUE} 形式的环境变量赋值（env 的常见前缀参数）。
     *
     * @param token 参数
     * @return true 表示赋值
     */
    private static boolean isAssignment(String token) {
        int equal = token == null ? -1 : token.indexOf('=');
        if (equal <= 0) {
            return false;
        }
        String name = token.substring(0, equal);
        if (!Character.isLetter(name.charAt(0)) && name.charAt(0) != '_') {
            return false;
        }
        for (int i = 1; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!Character.isLetterOrDigit(c) && c != '_') {
                return false;
            }
        }
        return true;
    }

    /**
     * 参数里是否含空白（被引号包成一段命令的特征）。
     *
     * @param token 程序名候选
     * @return true 表示内部含空白
     */
    private static boolean containsWhitespace(String token) {
        for (int i = 0; i < token.length(); i++) {
            if (Character.isWhitespace(token.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 取程序名的最后一段：{@code rm}、{@code /bin/rm}、{@code /usr/bin/rm}、{@code ./rm} 都是 {@code rm}。
     *
     * <p>容器是 Linux，大小写敏感，不做额外归一（{@code RM} 不是 {@code rm}）。
     *
     * @param token 参数
     * @return 程序名；空串表示没有可用名字
     */
    private static String programName(String token) {
        if (token == null) {
            return "";
        }
        int slash = Math.max(token.lastIndexOf('/'), token.lastIndexOf('\\'));
        return slash >= 0 ? token.substring(slash + 1) : token;
    }

    /**
     * 一条被拒绝的命令。
     *
     * @param program 被拦下的程序名（含包装器 / applet 展开后的真实程序），展示给模型
     * @param reason  一句原因，说明为什么不允许
     */
    public record Rejection(String program, String reason) {
    }
}
