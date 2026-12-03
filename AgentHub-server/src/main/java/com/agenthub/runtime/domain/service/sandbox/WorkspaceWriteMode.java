package com.agenthub.runtime.domain.service.sandbox;

/**
 * 沙箱内写文件的三种语义。所属域：runtime 的 domain。
 *
 * <p>用显式枚举而不是两个布尔，避免出现「append=true 且 overwrite=false」这种
 * 调用方自己都说不清的组合。
 */
public enum WorkspaceWriteMode {

    /** 覆盖写：文件不存在则创建 */
    OVERWRITE,

    /** 追加写：文件不存在则创建 */
    APPEND,

    /** 仅新建：文件已存在则失败，供车间类工具防止互相覆盖 */
    CREATE_NEW
}
