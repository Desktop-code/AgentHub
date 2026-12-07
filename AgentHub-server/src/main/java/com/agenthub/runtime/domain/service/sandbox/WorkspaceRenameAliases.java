package com.agenthub.runtime.domain.service.sandbox;

/**
 * 「两份都保留，分别改名」之后的旧短名落点改写口。所属域：runtime 的 domain。
 *
 * <p>用户选过「分别改名」后，会话根上已经只剩两个人各自的正式文件名，旧短名被腾空。
 * 写手（本地测试智能体常见）仍可能把旧短名写死，平台在这里按「写手成员键」把这次写入 /
 * 上交改到该写手那份正式文件，避免会话根再长出一个旧短名、再报一次同名冲突。
 *
 * <p>调用方与实现方：
 * <ul>
 *   <li>调用方：沙箱门面（工具读写路径，让工具结果带上真正落成的正式名）与上交服务
 *       （落点改写，兜住绕过工具直接写沙箱的文件）；</li>
 *   <li>实现方：{@code WorkspaceRenameAliasResolver}，只读清单与成员显示名，无副作用。</li>
 * </ul>
 *
 * <p>线程相关：实现方不得持有可变状态；同一会话可能在多条线路上并发调用。
 */
@FunctionalInterface
public interface WorkspaceRenameAliases {

    /**
     * 不连数据库 / 没有更名证据的兼容实现：一律不改写落点。
     */
    WorkspaceRenameAliases NONE = (sessionKey, runCode, memberKey, logicalPath) -> null;

    /**
     * 查一次写入 / 上交的实际落点。
     *
     * <p>两种入参都要认：写手仍写旧短名（{@code logicalPath} 等于改名前的短名）时改到他那份正式文件；
     * 写手已经在写自己的正式文件（{@code logicalPath} 等于该成员的正式名）时原样返回，
     * 让上交能识别「这就是追加到本人正式文件」，按同一条清单登记覆盖。
     *
     * @param sessionKey  归一化会话键，例如 {@code trial-860}
     * @param runCode     写入方所属运行编码（方案 / Agent 主键），可空；用于在多套方案间取精确的一份
     * @param memberKey   写入方成员键（方案内路由键），可空；空表示对不上具体写手，不做改写
     * @param logicalPath 本次要写的相对会话根逻辑路径，可能是旧短名，也可能已是本人正式名
     * @return 该写手那份正式文件与它的清单主键；不需要改写、或无法唯一对上时返回 {@code null}
     */
    Landing landing(String sessionKey, String runCode, String memberKey, String logicalPath);

    /**
     * 一次落点改写结果。
     *
     * @param path    该写手那份正式文件的相对会话根路径
     * @param entryId 这份正式文件在清单里的主键；追加是覆盖同一条登记，路径与主键都不变
     */
    record Landing(String path, Long entryId) {
    }
}
