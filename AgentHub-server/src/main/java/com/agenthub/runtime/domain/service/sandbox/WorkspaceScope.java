package com.agenthub.runtime.domain.service.sandbox;

import com.agenthub.runtime.domain.model.WorkspaceRunKind;

import java.util.ArrayList;
import java.util.List;

/**
 * 当前运行 / 线路的工作区作用域。所属域：runtime 的 domain。
 *
 * <p>一个作用域由若干层运行组成，最外层挂在会话根目录下，内层运行挂在父级线路的临时目录下：
 * <pre>
 * 会话根/
 *   .run/plan-88-1/            ← 方案运行根（并行时其下再拆 lane）
 *     lane-1/                  ← 线路 1
 *     lane-2/                  ← 线路 2
 *       .run/agent-3-9/        ← 内层运行只在本线路里领临时目录
 * </pre>
 *
 * <p>{@link #laneIndex()} 为 0 时不额外拆线路目录（单路 / 串行链）；
 * 为 1..N 时在运行根下再建 {@code lane-N}。界面仍称「线路 N」。
 *
 * <p>本类不碰文件系统；目录由 {@code WorkspaceSandbox} 还原，读写由门面统一执行。
 */
public record WorkspaceScope(String baseSessionId, String sessionKey, List<Segment> chain) {

    /** 防御性归一：链不可变，空链视为非法调用前的安全空值。 */
    public WorkspaceScope {
        baseSessionId = baseSessionId == null ? "" : baseSessionId;
        sessionKey = sessionKey == null ? "" : sessionKey;
        chain = chain == null ? List.of() : List.copyOf(chain);
    }

    /**
     * 建立最外层运行作用域。
     *
     * @param baseSessionId 原始会话标识（下载 / 兼容旧解析用）
     * @param sessionKey    已归一化的会话键
     * @param kind          运行类型
     * @param runCode       业务编码（方案 / 工作流 / Agent 主键），只用于目录名
     * @param runId         本次运行稳定标识
     * @return 单线路作用域
     */
    public static WorkspaceScope root(String baseSessionId, String sessionKey,
                                      WorkspaceRunKind kind, String runCode, String runId) {
        Segment segment = new Segment(kind, runCode, runId, 0, "");
        return new WorkspaceScope(baseSessionId, sessionKey, List.of(segment));
    }

    /**
     * 在父作用域内新开一层内层运行（方案里的目标方案 / 工作台委托的工作流）。
     *
     * @param kind    内层运行类型
     * @param runCode 内层业务编码
     * @param runId   内层运行稳定标识
     * @return 新作用域；父链原样保留
     */
    public WorkspaceScope nested(WorkspaceRunKind kind, String runCode, String runId) {
        List<Segment> next = new ArrayList<>(chain);
        next.add(new Segment(kind, runCode, runId, 0, ""));
        return new WorkspaceScope(baseSessionId, sessionKey, next);
    }

    /**
     * 派到某条并行线路。只改当前层的线路号与成员，不新开运行层。
     *
     * @param laneIndex 线路号；0 表示不分线，1..N 对应界面「线路 N」
     * @param memberKey 成员键，仅用于清单署名，不进目录
     * @return 本线路作用域
     */
    public WorkspaceScope lane(int laneIndex, String memberKey) {
        if (chain.isEmpty()) {
            return this;
        }
        List<Segment> next = new ArrayList<>(chain);
        Segment self = next.remove(next.size() - 1);
        next.add(new Segment(self.kind(), self.runCode(), self.runId(),
                Math.max(0, laneIndex), memberKey == null ? "" : memberKey));
        return new WorkspaceScope(baseSessionId, sessionKey, next);
    }

    /**
     * @return 当前层是否已经拆成并行线路
     */
    public boolean parallelLane() {
        return laneIndex() > 0;
    }

    /**
     * @return 当前层运行类型；空链为 null
     */
    public WorkspaceRunKind kind() {
        return chain.isEmpty() ? null : self().kind();
    }

    /**
     * @return 当前层运行编码；空链为空串
     */
    public String runCode() {
        return chain.isEmpty() ? "" : self().runCode();
    }

    /**
     * @return 当前层运行标识；空链为空串
     */
    public String runId() {
        return chain.isEmpty() ? "" : self().runId();
    }

    /**
     * @return 当前线路号；空链 / 单路为 0
     */
    public int laneIndex() {
        return chain.isEmpty() ? 0 : self().laneIndex();
    }

    /**
     * @return 当前成员键；可空
     */
    public String memberKey() {
        return chain.isEmpty() ? "" : self().memberKey();
    }

    /**
     * 写入方所属的成员层：从本层沿父链向上找最近的带成员键的一层。
     *
     * <p>为什么不能只看本层：内层运行（方案里的目标方案、工作台委托的运行）本身不带成员键，
     * 但它的沙箱挂在某条线路下，产物最终仍算那条线路的成员。已各自更名的旧短名要按
     * 写手成员键改写落点，内层运行也得沿父链取到所属成员。
     *
     * @return 带成员键的那一层；整条链都没有成员键时为空
     */
    public java.util.Optional<Segment> writerSegment() {
        for (int index = chain.size() - 1; index >= 0; index--) {
            Segment segment = chain.get(index);
            if (!segment.memberKey().isBlank()) {
                return java.util.Optional.of(segment);
            }
        }
        return java.util.Optional.empty();
    }

    /**
     * @return 父作用域；最外层返回自身
     */
    public WorkspaceScope parent() {
        if (chain.size() <= 1) {
            return this;
        }
        return new WorkspaceScope(baseSessionId, sessionKey, chain.subList(0, chain.size() - 1));
    }

    /**
     * @return 最外层运行作用域；清单归属用
     */
    public WorkspaceScope outermost() {
        if (chain.size() <= 1) {
            return this;
        }
        return new WorkspaceScope(baseSessionId, sessionKey, chain.subList(0, 1));
    }

    /**
     * 拼成引擎注入的会话标识。模型只看到 {@code /workspace/}，看不到这段编码的含义。
     *
     * @return 带作用域的原始会话标识
     */
    public String scopedSessionId() {
        return WorkspaceScopeCodec.encode(baseSessionId, chain);
    }

    /**
     * @return 作用域链稳定字符串，供日志与容器名使用；不含绝对路径
     */
    public String chainKey() {
        return WorkspaceScopeCodec.encode("", chain);
    }

    /**
     * 整次运行的稳定键：只取最外层运行，抹掉线路号与成员。
     * <p>为什么不用 {@link #chainKey()}：线路只改最外层段的字段，兄弟线路的链键互不相同，
     * 但结算记录 / 写入关闭标记必须挂在「同一个运行」上，不能每条线各记一份。
     *
     * @return 最外层运行键；空链为空串
     */
    public String runKey() {
        if (chain.isEmpty()) {
            return "";
        }
        Segment outer = chain.get(0);
        Segment neutral = new Segment(outer.kind(), outer.runCode(), outer.runId(), 0, "");
        return WorkspaceScopeCodec.encode("", List.of(neutral));
    }

    private Segment self() {
        return chain.get(chain.size() - 1);
    }

    /**
     * 一层运行。线路号与成员属于该层，内层运行从 0 开始重新分线。
     *
     * @param kind      运行类型
     * @param runCode   业务编码
     * @param runId     运行稳定标识
     * @param laneIndex 线路号；0 表示单路
     * @param memberKey 成员键；可空
     */
    public record Segment(WorkspaceRunKind kind, String runCode, String runId,
                          int laneIndex, String memberKey) {

        /** 防御性归一：枚举 / 标识缺失时用占位，路径解析仍会做白名单。 */
        public Segment {
            kind = kind == null ? WorkspaceRunKind.AGENT : kind;
            runCode = runCode == null ? "" : runCode;
            runId = runId == null ? "" : runId;
            laneIndex = Math.max(0, laneIndex);
            memberKey = memberKey == null ? "" : memberKey;
        }
    }
}
