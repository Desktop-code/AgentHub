package com.agenthub.runtime.domain.service.sandbox;

import com.agenthub.runtime.domain.model.WorkspaceRunKind;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceAccessException;

import java.util.ArrayList;
import java.util.List;

/**
 * 工作区运行作用域的会话标识编解码。所属域：runtime 的 domain。
 *
 * <p>为什么把作用域编码进引擎注入的 {@code sessionId}：文件工具只拿得到
 * {@code RuntimeContext.sessionId}，不能新增「运行 id / 线路号 / 绝对路径」参数，
 * 否则模型就能自己指定别人的沙箱。这里把服务端派工算出的作用域拼到会话标识尾部，
 * 工具、长结果落盘、命令工具、下载解析仍走同一条沙箱门面，模型不可见、不可改。
 *
 * <p>编码只含相对目录描述（类型 / 编码 / runId / 线路 / 成员），不含宿主绝对路径；
 * 目录由 {@code WorkspaceSandbox} 在会话根下逐层还原。
 *
 * <p>线程安全：纯函数。
 */
public final class WorkspaceScopeCodec {

    /** 作用域标记；base 会话标识本身被 {@code normalizeSessionKey} 白名单化，不会含这个标记 */
    private static final String MARKER = "~ahws1~";
    /** 字段分隔；段之间用逗号组成父链 */
    private static final String FIELD = ":";
    private static final String SEGMENT = ",";
    /** 单个字段长度上限；过长的编码只会成为攻击面 */
    private static final int MAX_FIELD = 96;

    private WorkspaceScopeCodec() {
    }

    /**
     * 把父链拼到会话标识尾部。
     *
     * @param baseSessionId 原始会话标识（可带旧的 agent / 纳秒后缀）
     * @param chain         作用域链，按外层到内层排列
     * @return 带作用域的会话标识；链为空时原样返回
     */
    public static String encode(String baseSessionId, List<WorkspaceScope.Segment> chain) {
        if (baseSessionId == null || chain == null || chain.isEmpty()) {
            return baseSessionId;
        }
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < chain.size(); i++) {
            WorkspaceScope.Segment segment = chain.get(i);
            if (i > 0) {
                body.append(SEGMENT);
            }
            body.append(segment.kind().directoryPrefix())
                    .append(FIELD).append(safe(segment.runCode()))
                    .append(FIELD).append(safe(segment.runId()))
                    .append(FIELD).append(Math.max(0, segment.laneIndex()))
                    .append(FIELD).append(safe(segment.memberKey()));
        }
        return baseSessionId + MARKER + body;
    }

    /**
     * 解析会话标识里的作用域。没有标记时返回空链。
     *
     * @param rawSessionId 引擎注入的会话标识
     * @return 解码结果；base 为去掉作用域后的会话标识
     * @throws WorkspaceAccessException 标记存在但内容非法
     */
    public static Decoded decode(String rawSessionId) {
        String raw = rawSessionId == null ? "" : rawSessionId;
        int at = raw.indexOf(MARKER);
        if (at < 0) {
            return new Decoded(raw, List.of());
        }
        String base = raw.substring(0, at);
        String body = raw.substring(at + MARKER.length());
        if (body.isBlank()) {
            throw new WorkspaceAccessException("工作区作用域标识为空，无法定位本次运行目录。");
        }
        List<WorkspaceScope.Segment> chain = new ArrayList<>();
        for (String part : body.split(SEGMENT, -1)) {
            String[] fields = part.split(FIELD, -1);
            if (fields.length != 5) {
                throw new WorkspaceAccessException("工作区作用域标识不合法，无法定位本次运行目录。");
            }
            int lane;
            try {
                lane = Integer.parseInt(fields[3]);
            } catch (NumberFormatException ex) {
                throw new WorkspaceAccessException("工作区线路标识不合法，无法定位本次运行目录。");
            }
            chain.add(new WorkspaceScope.Segment(
                    WorkspaceRunKind.parse(fields[0]), safe(fields[1]), safe(fields[2]),
                    Math.max(0, lane), safe(fields[4])));
        }
        return new Decoded(base, List.copyOf(chain));
    }

    /**
     * @param raw 原始值
     * @return 只保留目录名安全的字符；空值归一为空串
     */
    public static String safe(String raw) {
        String value = raw == null ? "" : raw.trim().replaceAll("[^A-Za-z0-9_-]", "_");
        if (value.length() > MAX_FIELD) {
            value = value.substring(0, MAX_FIELD);
        }
        return value;
    }

    /**
     * 解码结果。
     *
     * @param base  去掉作用域后的原始会话标识
     * @param chain 作用域链；无作用域时为空表
     */
    public record Decoded(String base, List<WorkspaceScope.Segment> chain) {

        /** 防御性归一。 */
        public Decoded {
            base = base == null ? "" : base;
            chain = chain == null ? List.of() : List.copyOf(chain);
        }
    }
}
