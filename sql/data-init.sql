-- =============================================================================
-- AgentHub · sys / 平台基础数据初始化
-- 文件：sql/data-init.sql
--
-- 【定位】
--   新库三份正式初始化脚本的第 2 份：sql/agenthub.sql → 本文件 → sql/data-init-agent.sql
--   本文件只放 **sys 与平台基础**：
--     sys_dept / sys_user / sys_role / sys_user_role / sys_menu / sys_role_menu
--     tool_source（BUILTIN）、tool_item（7 个内置工具）
--     prompt_global_constraint（L1 平台约束）
--     prompt_template（CHAT / ROUTER / REWRITE / SUMMARY / MEMORY 五条模板头，不含段落）
--
-- 【不放什么】
--   * 提示词 L2 段落、接待助手、入口方案与候选、工作台权限码：在 sql/data-init-agent.sql
--   * 示例专家 / Skill / 示例工作流：在 sql/data-init-test-tmp.sql（测试用，新库不必跑）
--   * 模型供应商 / 凭证 / 实例：Key 只能界面加密保存，任何 SQL 都不写
--   * 知识库 / 文档：建库要建向量集合并锁维度，只能在界面做
--
-- 【执行口径】
--   ⚠ 本文件**不是幂等脚本**：固定主键直插，已初始化的库重跑会主键冲突或产生重复行。
--   只在新库跑一次。存量库补数据请对照当前 sql/agenthub.sql 的表结构与 sql/data-init-agent.sql 的种子口径
--   人工补齐缺项；本文件同样不能在旧库重跑。数据增量脚本以后单独出，未出之前只做人工对照。
--
-- 【菜单种子口径（2026-11-15 清理）】
--   * 只保留「产品里还有页面 / 还有接口权限校验」的菜单；
--   * 不再收录历史上已删掉的行（原 87 / 123 / 124 / 125，deleted=1 的僵尸菜单），
--     也不收录已被合并的两个隐藏父菜单（原 100 / 104，子权限行早已挂到「提示词模板库」109 下）；
--     原 127「多智能体查询」随废弃权限码 agent:route:view 一并去掉（后端零引用）；
--   * **不重排任何主键 id**：删掉的号段留空，新库执行后 id 仍是 1..133 的子集，
--     已有库用 sql/temp/data-fix-menu-drop-stale-2026-11-15.sql 按需清理（不算新库必跑）。
--
-- 【字符集 / 排序规则】与 sql/agenthub.sql、Compose collation-server 一致：
--   utf8mb4 + utf8mb4_general_ci，避免连接排序规则与表列混用。
-- =============================================================================

SET NAMES utf8mb4 COLLATE utf8mb4_general_ci;
USE agenthub;

-- sys_dept
INSERT INTO sys_dept (id, parent_id, name, path, sort, leader_user_id, phone, status, deleted, created_by, create_time, updated_by, update_time) VALUES (1, 0, '总部', '0,1', 0, NULL, NULL, 1, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-29 02:48:33');

-- sys_user
INSERT INTO sys_user (id, dept_id, username, password_hash, nickname, email, phone, avatar_url, gender, status, is_admin, last_login_time, last_login_ip, deleted, created_by, create_time, updated_by, update_time) VALUES (1, 1, 'admin', '$2b$10$/OXyT/KuBXP9re.PdQtIvO9hitkJgo5WghPFV69rglvC8vojGvm6i', '系统管理员', NULL, NULL, NULL, 0, 1, 1, '2026-10-29 02:54:07', '0:0:0:0:0:0:0:1', 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-29 02:54:06');

-- sys_role
INSERT INTO sys_role (id, code, name, data_scope, sort, status, remark, deleted, created_by, create_time, updated_by, update_time) VALUES (1, 'admin', '超级管理员', 4, 0, 1, '全部数据范围', 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');

-- sys_user_role
INSERT INTO sys_user_role (user_id, role_id) VALUES (1, 1);

-- sys_menu
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (1, 0, 1, '管理', '/system', 'layout/AdminLayout', NULL, '', 'Setting', 1, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', 1, '2026-10-29 02:50:11');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (2, 1, 2, '用户管理', '/system/user', 'system/user/index', NULL, 'system:user:list', 'User', 10, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (3, 1, 2, '角色管理', '/system/role', 'system/role/index', NULL, 'system:role:list', 'UserFilled', 20, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (4, 1, 2, '菜单管理', '/system/menu', 'system/menu/index', NULL, 'system:menu:list', 'Menu', 30, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (5, 1, 2, '部门管理', '/system/dept', 'system/dept/index', NULL, 'system:dept:list', 'OfficeBuilding', 40, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (6, 1, 2, '应用管理', '/system/app', 'system/app/index', NULL, 'system:app:list', 'Connection', 50, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (7, 1, 2, '登录日志', '/system/login-log', 'system/login-log/index', NULL, 'system:log:login', 'Tickets', 60, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (8, 1, 2, '操作日志', '/system/oper-log', 'system/oper-log/index', NULL, 'system:log:oper', 'Document', 70, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (9, 2, 3, '用户新增', NULL, NULL, NULL, 'system:user:add', NULL, 1, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (10, 2, 3, '用户编辑', NULL, NULL, NULL, 'system:user:edit', NULL, 2, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (11, 2, 3, '用户删除', NULL, NULL, NULL, 'system:user:remove', NULL, 3, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (12, 2, 3, '重置密码', NULL, NULL, NULL, 'system:user:resetPwd', NULL, 4, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (13, 2, 3, '分配角色', NULL, NULL, NULL, 'system:user:role', NULL, 5, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (14, 3, 3, '角色新增', NULL, NULL, NULL, 'system:role:add', NULL, 1, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (15, 3, 3, '角色编辑', NULL, NULL, NULL, 'system:role:edit', NULL, 2, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (16, 3, 3, '角色删除', NULL, NULL, NULL, 'system:role:remove', NULL, 3, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (17, 3, 3, '分配菜单', NULL, NULL, NULL, 'system:role:menu', NULL, 4, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (18, 4, 3, '菜单新增', NULL, NULL, NULL, 'system:menu:add', NULL, 1, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (19, 4, 3, '菜单编辑', NULL, NULL, NULL, 'system:menu:edit', NULL, 2, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (20, 4, 3, '菜单删除', NULL, NULL, NULL, 'system:menu:remove', NULL, 3, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (21, 5, 3, '部门新增', NULL, NULL, NULL, 'system:dept:add', NULL, 1, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (22, 5, 3, '部门编辑', NULL, NULL, NULL, 'system:dept:edit', NULL, 2, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (23, 5, 3, '部门删除', NULL, NULL, NULL, 'system:dept:remove', NULL, 3, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (24, 6, 3, '应用新增', NULL, NULL, NULL, 'system:app:add', NULL, 1, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (25, 6, 3, '应用编辑', NULL, NULL, NULL, 'system:app:edit', NULL, 2, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (26, 6, 3, '应用删除', NULL, NULL, NULL, 'system:app:remove', NULL, 3, 1, 1, 0, 0, NULL, '2026-10-25 00:27:18', NULL, '2026-10-25 00:27:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (27, 0, 4, '配置中心', '/access', 'layout/AdminLayout', NULL, '', 'Link', 2, 1, 1, 0, 0, NULL, '2026-10-25 02:19:18', 1, '2026-10-28 10:48:24');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (28, 27, 2, '模型管理', '/access/models', 'model/index', NULL, 'model:provider:list', 'Cpu', 10, 1, 1, 0, 0, NULL, '2026-10-25 02:19:18', NULL, '2026-10-25 02:19:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (29, 28, 3, '新建供应商', NULL, NULL, NULL, 'model:provider:add', NULL, 1, 1, 1, 0, 0, NULL, '2026-10-25 02:19:18', NULL, '2026-10-25 02:19:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (30, 28, 3, '编辑供应商', NULL, NULL, NULL, 'model:provider:edit', NULL, 2, 1, 1, 0, 0, NULL, '2026-10-25 02:19:18', NULL, '2026-10-25 02:19:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (31, 28, 3, '删除供应商', NULL, NULL, NULL, 'model:provider:remove', NULL, 3, 1, 1, 0, 0, NULL, '2026-10-25 02:19:18', NULL, '2026-10-25 02:19:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (32, 28, 3, '重置密钥', NULL, NULL, NULL, 'model:provider:resetKey', NULL, 4, 1, 1, 0, 0, NULL, '2026-10-25 02:19:18', NULL, '2026-10-25 02:19:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (33, 28, 3, '实例查询', NULL, NULL, NULL, 'model:instance:list', NULL, 5, 1, 1, 0, 0, NULL, '2026-10-25 02:19:18', NULL, '2026-10-25 02:19:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (34, 28, 3, '新建实例', NULL, NULL, NULL, 'model:instance:add', NULL, 6, 1, 1, 0, 0, NULL, '2026-10-25 02:19:18', NULL, '2026-10-25 02:19:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (35, 28, 3, '编辑实例', NULL, NULL, NULL, 'model:instance:edit', NULL, 7, 1, 1, 0, 0, NULL, '2026-10-25 02:19:18', NULL, '2026-10-25 02:19:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (36, 28, 3, '删除实例', NULL, NULL, NULL, 'model:instance:remove', NULL, 8, 1, 1, 0, 0, NULL, '2026-10-25 02:19:18', NULL, '2026-10-25 02:19:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (37, 28, 3, '连通测试', NULL, NULL, NULL, 'model:instance:test', NULL, 9, 1, 1, 0, 0, NULL, '2026-10-25 02:19:18', NULL, '2026-10-25 02:19:18');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (38, 27, 2, '工具管理', '/access/tools', 'tool/index', NULL, 'tool:source:list', 'Connection', 20, 1, 1, 0, 0, NULL, '2026-10-25 04:10:57', NULL, '2026-10-25 04:10:57');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (39, 38, 3, '新建 MCP 源', NULL, NULL, NULL, 'tool:source:add', NULL, 1, 1, 1, 0, 0, NULL, '2026-10-25 04:10:57', NULL, '2026-10-25 04:10:57');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (40, 38, 3, '编辑工具源', NULL, NULL, NULL, 'tool:source:edit', NULL, 2, 1, 1, 0, 0, NULL, '2026-10-25 04:10:57', NULL, '2026-10-25 04:10:57');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (41, 38, 3, '删除工具源', NULL, NULL, NULL, 'tool:source:remove', NULL, 3, 1, 1, 0, 0, NULL, '2026-10-25 04:10:57', NULL, '2026-10-25 04:10:57');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (42, 38, 3, '启停工具源', NULL, NULL, NULL, 'tool:source:enable', NULL, 4, 1, 1, 0, 0, NULL, '2026-10-25 04:10:57', NULL, '2026-10-25 04:10:57');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (43, 38, 3, '同步 MCP', NULL, NULL, NULL, 'tool:source:sync', NULL, 5, 1, 1, 0, 0, NULL, '2026-10-25 04:10:57', NULL, '2026-10-25 04:10:57');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (44, 38, 3, '工具项查询', NULL, NULL, NULL, 'tool:item:list', NULL, 6, 1, 1, 0, 0, NULL, '2026-10-25 04:10:57', NULL, '2026-10-25 04:10:57');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (45, 38, 3, '新建工具项', NULL, NULL, NULL, 'tool:item:add', NULL, 7, 1, 1, 0, 0, NULL, '2026-10-25 04:10:57', NULL, '2026-10-25 04:10:57');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (46, 38, 3, '编辑工具项', NULL, NULL, NULL, 'tool:item:edit', NULL, 8, 1, 1, 0, 0, NULL, '2026-10-25 04:10:57', NULL, '2026-10-25 04:10:57');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (47, 38, 3, '删除工具项', NULL, NULL, NULL, 'tool:item:remove', NULL, 9, 1, 1, 0, 0, NULL, '2026-10-25 04:10:57', NULL, '2026-10-25 04:10:57');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (48, 38, 3, '启停工具项', NULL, NULL, NULL, 'tool:item:enable', NULL, 10, 1, 1, 0, 0, NULL, '2026-10-25 04:10:57', NULL, '2026-10-25 04:10:57');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (49, 38, 3, '工具项同步', NULL, NULL, NULL, 'tool:item:sync', NULL, 11, 1, 1, 0, 0, NULL, '2026-10-25 04:10:57', NULL, '2026-10-25 04:10:57');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (50, 27, 2, 'Skill 管理', '/access/skills', 'skill/index', NULL, 'skill:list', 'MagicStick', 30, 1, 1, 0, 0, NULL, '2026-10-25 11:08:41', NULL, '2026-10-25 11:08:41');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (51, 50, 3, 'Skill查询', NULL, NULL, NULL, 'skill:list', NULL, 1, 1, 1, 0, 0, NULL, '2026-10-25 11:08:41', NULL, '2026-10-25 11:08:41');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (52, 50, 3, '新建Skill', NULL, NULL, NULL, 'skill:add', NULL, 2, 1, 1, 0, 0, NULL, '2026-10-25 11:08:41', NULL, '2026-10-25 11:08:41');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (53, 50, 3, '编辑Skill', NULL, NULL, NULL, 'skill:edit', NULL, 3, 1, 1, 0, 0, NULL, '2026-10-25 11:08:41', NULL, '2026-10-25 11:08:41');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (54, 50, 3, '删除Skill', NULL, NULL, NULL, 'skill:remove', NULL, 4, 1, 1, 0, 0, NULL, '2026-10-25 11:08:41', NULL, '2026-10-25 11:08:41');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (55, 50, 3, '启停Skill', NULL, NULL, NULL, 'skill:enable', NULL, 5, 1, 1, 0, 0, NULL, '2026-10-25 11:08:41', NULL, '2026-10-25 11:08:41');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (56, 0, 4, '智能体中心', '/agent', '', NULL, '', 'Cpu', 50, 1, 1, 0, 0, NULL, '2026-10-25 11:41:34', 1, '2026-10-28 10:48:37');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (57, 56, 2, 'Agent 管理', '/agent/list', 'agent/list/index', NULL, 'agent:list', 'Monitor', 10, 1, 1, 0, 0, NULL, '2026-10-25 11:41:34', NULL, '2026-10-25 11:41:34');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (58, 57, 3, 'Agent查询', NULL, NULL, NULL, 'agent:list', NULL, 1, 1, 1, 0, 0, NULL, '2026-10-25 11:41:34', NULL, '2026-10-25 11:41:34');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (59, 57, 3, '新建Agent', NULL, NULL, NULL, 'agent:add', NULL, 2, 1, 1, 0, 0, NULL, '2026-10-25 11:41:34', NULL, '2026-10-25 11:41:34');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (60, 57, 3, '编辑Agent', NULL, NULL, NULL, 'agent:edit', NULL, 3, 1, 1, 0, 0, NULL, '2026-10-25 11:41:34', NULL, '2026-10-25 11:41:34');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (61, 57, 3, '删除Agent', NULL, NULL, NULL, 'agent:remove', NULL, 4, 1, 1, 0, 0, NULL, '2026-10-25 11:41:34', NULL, '2026-10-25 11:41:34');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (62, 57, 3, '启停Agent', NULL, NULL, NULL, 'agent:enable', NULL, 5, 1, 1, 0, 0, NULL, '2026-10-25 11:41:34', NULL, '2026-10-25 11:41:34');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (63, 57, 3, '绑定资源', NULL, NULL, NULL, 'agent:bind', NULL, 6, 1, 1, 0, 0, NULL, '2026-10-25 11:41:34', NULL, '2026-10-25 11:41:34');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (64, 56, 2, '智能问答', '/agent/trial', 'agent/trial/index', NULL, 'runtime:trial:list', 'VideoPlay', 20, 0, 1, 0, 0, NULL, '2026-10-25 12:17:49', 1, '2026-10-29 03:41:37');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (65, 64, 3, '试跑会话查询', NULL, NULL, NULL, 'runtime:trial:list', NULL, 1, 1, 1, 0, 0, NULL, '2026-10-25 12:17:49', NULL, '2026-10-25 12:17:49');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (66, 64, 3, '发起试跑', NULL, NULL, NULL, 'runtime:trial:run', NULL, 2, 1, 1, 0, 0, NULL, '2026-10-25 12:17:49', NULL, '2026-10-25 12:17:49');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (67, 0, 4, '运营', '/ops', '', NULL, '', 'DataAnalysis', 60, 1, 1, 0, 0, NULL, '2026-10-26 18:38:24', 1, '2026-10-28 10:48:46');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (68, 67, 2, 'Token 用量', '/ops/billing', 'billing/index', NULL, 'billing:ledger:list', 'Coin', 10, 1, 1, 0, 0, NULL, '2026-10-26 18:38:24', NULL, '2026-10-26 18:38:24');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (69, 68, 3, '流水分页', NULL, NULL, NULL, 'billing:ledger:list', NULL, 1, 1, 1, 0, 0, NULL, '2026-10-26 18:38:24', NULL, '2026-10-26 18:38:24');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (70, 68, 3, '日汇总查询', NULL, NULL, NULL, 'billing:daily:list', NULL, 2, 1, 1, 0, 0, NULL, '2026-10-26 18:38:24', NULL, '2026-10-26 18:38:24');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (71, 68, 3, '单价查询', NULL, NULL, NULL, 'billing:price:list', NULL, 3, 1, 1, 0, 0, NULL, '2026-10-26 18:38:24', NULL, '2026-10-26 18:38:24');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (72, 68, 3, '新建单价', NULL, NULL, NULL, 'billing:price:add', NULL, 4, 1, 1, 0, 0, NULL, '2026-10-26 18:38:24', NULL, '2026-10-26 18:38:24');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (73, 68, 3, '编辑单价', NULL, NULL, NULL, 'billing:price:edit', NULL, 5, 1, 1, 0, 0, NULL, '2026-10-26 18:38:24', NULL, '2026-10-26 18:38:24');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (74, 68, 3, '删除单价', NULL, NULL, NULL, 'billing:price:remove', NULL, 6, 1, 1, 0, 0, NULL, '2026-10-26 18:38:24', NULL, '2026-10-26 18:38:24');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (75, 68, 3, '启停单价', NULL, NULL, NULL, 'billing:price:enable', NULL, 7, 1, 1, 0, 0, NULL, '2026-10-26 18:38:24', NULL, '2026-10-26 18:38:24');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (76, 67, 2, '调用追踪', '/ops/traces', 'obs/trace/index', NULL, 'obs:trace:list', 'Aim', 20, 1, 1, 0, 0, NULL, '2026-10-26 22:23:21', NULL, '2026-10-26 22:23:21');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (77, 76, 3, 'Trace查询', NULL, NULL, NULL, 'obs:trace:list', NULL, 1, 1, 1, 0, 0, NULL, '2026-10-26 22:23:22', NULL, '2026-10-26 22:23:22');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (78, 76, 3, 'Span详情', NULL, NULL, NULL, 'obs:span:list', NULL, 2, 1, 1, 0, 0, NULL, '2026-10-26 22:23:22', NULL, '2026-10-26 22:23:22');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (79, 67, 2, '记忆管理', '/agent/memory', 'memory/index', NULL, 'memory:item:list', 'Notebook', 30, 1, 1, 0, 0, NULL, '2026-10-27 10:41:01', 1, '2026-10-29 02:43:39');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (80, 79, 3, '记忆查询', NULL, NULL, NULL, 'memory:item:list', NULL, 1, 1, 1, 0, 0, NULL, '2026-10-27 10:41:01', NULL, '2026-10-27 10:41:01');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (81, 79, 3, '新建记忆', NULL, NULL, NULL, 'memory:item:add', NULL, 2, 1, 1, 0, 0, NULL, '2026-10-27 10:41:01', NULL, '2026-10-27 10:41:01');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (82, 79, 3, '编辑记忆', NULL, NULL, NULL, 'memory:item:edit', NULL, 3, 1, 1, 0, 0, NULL, '2026-10-27 10:41:01', NULL, '2026-10-27 10:41:01');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (83, 79, 3, '删除记忆', NULL, NULL, NULL, 'memory:item:remove', NULL, 4, 1, 1, 0, 0, NULL, '2026-10-27 10:41:01', NULL, '2026-10-27 10:41:01');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (84, 79, 3, '启停记忆', NULL, NULL, NULL, 'memory:item:enable', NULL, 5, 1, 1, 0, 0, NULL, '2026-10-27 10:41:01', NULL, '2026-10-27 10:41:01');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (85, 79, 3, '策略查询', NULL, NULL, NULL, 'memory:policy:list', NULL, 6, 1, 1, 0, 0, NULL, '2026-10-27 10:41:01', NULL, '2026-10-27 10:41:01');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (86, 79, 3, '编辑策略', NULL, NULL, NULL, 'memory:policy:edit', NULL, 7, 1, 1, 0, 0, NULL, '2026-10-27 10:41:01', NULL, '2026-10-27 10:41:01');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (88, 27, 2, '知识库', '/access/kb', 'rag/kb/index', NULL, 'rag:kb:list', 'Collection', 40, 1, 1, 0, 0, NULL, '2026-10-30 04:25:35', NULL, '2026-10-30 04:25:35');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (89, 88, 3, '知识库查询', NULL, NULL, NULL, 'rag:kb:list', NULL, 1, 1, 1, 0, 0, NULL, '2026-10-30 04:25:35', NULL, '2026-10-30 04:25:35');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (90, 88, 3, '新建知识库', NULL, NULL, NULL, 'rag:kb:add', NULL, 2, 1, 1, 0, 0, NULL, '2026-10-30 04:25:35', NULL, '2026-10-30 04:25:35');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (91, 88, 3, '编辑知识库', NULL, NULL, NULL, 'rag:kb:edit', NULL, 3, 1, 1, 0, 0, NULL, '2026-10-30 04:25:35', NULL, '2026-10-30 04:25:35');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (92, 88, 3, '删除知识库', NULL, NULL, NULL, 'rag:kb:remove', NULL, 4, 1, 1, 0, 0, NULL, '2026-10-30 04:25:35', NULL, '2026-10-30 04:25:35');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (93, 88, 3, '重建集合', NULL, NULL, NULL, 'rag:kb:rebuild', NULL, 5, 1, 1, 0, 0, NULL, '2026-10-30 04:25:35', NULL, '2026-10-30 04:25:35');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (94, 88, 3, '文档查询', NULL, NULL, NULL, 'rag:doc:list', NULL, 6, 1, 1, 0, 0, NULL, '2026-10-30 06:04:10', NULL, '2026-10-30 06:04:10');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (95, 88, 3, '上传文档', NULL, NULL, NULL, 'rag:doc:upload', NULL, 7, 1, 1, 0, 0, NULL, '2026-10-30 06:04:10', NULL, '2026-10-30 06:04:10');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (96, 88, 3, '重试入库', NULL, NULL, NULL, 'rag:doc:retry', NULL, 8, 1, 1, 0, 0, NULL, '2026-10-30 06:04:10', NULL, '2026-10-30 06:04:10');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (97, 88, 3, '删除文档', NULL, NULL, NULL, 'rag:doc:remove', NULL, 9, 1, 1, 0, 0, NULL, '2026-10-30 06:04:10', NULL, '2026-10-30 06:04:10');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (98, 88, 3, '查看切片', NULL, NULL, NULL, 'rag:doc:chunk', NULL, 10, 1, 1, 0, 0, NULL, '2026-10-31 00:28:43', NULL, '2026-10-31 00:28:43');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (99, 88, 3, '重新切片', NULL, NULL, NULL, 'rag:doc:rechunk', NULL, 11, 1, 1, 0, 0, NULL, '2026-10-31 00:28:43', NULL, '2026-10-31 00:28:43');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (101, 109, 3, '约束查询', NULL, NULL, NULL, 'prompt:l1:list', NULL, 1, 1, 1, 0, 0, NULL, '2026-10-31 02:45:05', NULL, '2026-10-31 03:33:39');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (102, 109, 3, '编辑约束', NULL, NULL, NULL, 'prompt:l1:edit', NULL, 2, 1, 1, 0, 0, NULL, '2026-10-31 02:45:05', NULL, '2026-10-31 03:33:39');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (103, 109, 3, '发布约束', NULL, NULL, NULL, 'prompt:l1:publish', NULL, 3, 1, 1, 0, 0, NULL, '2026-10-31 02:45:05', NULL, '2026-10-31 03:33:39');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (105, 109, 3, '模板查询', NULL, NULL, NULL, 'prompt:template:list', NULL, 1, 1, 1, 0, 0, NULL, '2026-10-31 02:45:05', NULL, '2026-10-31 03:33:39');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (106, 109, 3, '新建模板', NULL, NULL, NULL, 'prompt:template:add', NULL, 2, 1, 1, 0, 0, NULL, '2026-10-31 02:45:05', NULL, '2026-10-31 03:33:39');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (107, 109, 3, '编辑模板', NULL, NULL, NULL, 'prompt:template:edit', NULL, 3, 1, 1, 0, 0, NULL, '2026-10-31 02:45:05', NULL, '2026-10-31 03:33:39');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (108, 109, 3, '发布模板', NULL, NULL, NULL, 'prompt:template:publish', NULL, 4, 1, 1, 0, 0, NULL, '2026-10-31 02:45:05', NULL, '2026-10-31 03:33:39');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (109, 27, 2, '提示词模板库', '/access/prompt-center', 'prompt/center', NULL, 'prompt:l1:list', 'Document', 55, 1, 1, 0, 0, NULL, '2026-10-31 03:33:39', NULL, '2026-10-31 03:33:39');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (110, 67, 2, 'Agent 评测', '/ops/eval', 'eval/console/index', NULL, 'eval:suite:view', 'Finished', 40, 1, 1, 0, 0, 1, '2026-11-03 16:45:14', 1, '2026-11-03 16:45:14');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (111, 110, 3, '套件查询', NULL, NULL, NULL, 'eval:suite:view', NULL, 1, 1, 1, 0, 0, 1, '2026-11-03 16:45:14', 1, '2026-11-03 16:45:14');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (112, 110, 3, '套件编辑', NULL, NULL, NULL, 'eval:suite:edit', NULL, 2, 1, 1, 0, 0, 1, '2026-11-03 16:45:14', 1, '2026-11-03 16:45:14');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (113, 110, 3, '跑批触发', NULL, NULL, NULL, 'eval:run:trigger', NULL, 3, 1, 1, 0, 0, 1, '2026-11-03 16:45:14', 1, '2026-11-03 16:45:14');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (114, 110, 3, '跑批查看', NULL, NULL, NULL, 'eval:run:view', NULL, 4, 1, 1, 0, 0, 1, '2026-11-03 16:45:14', 1, '2026-11-03 16:45:14');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (115, 110, 3, '跑批取消', NULL, NULL, NULL, 'eval:run:cancel', NULL, 5, 1, 1, 0, 0, 1, '2026-11-03 16:45:14', 1, '2026-11-03 16:45:14');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (116, 0, 4, '编排', '/orchestration', '', NULL, '', 'Guide', 55, 1, 1, 0, 0, 1, '2026-11-04 00:29:43', 1, '2026-11-04 00:29:43');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (117, 116, 2, '工作流', '/orchestration/workflow', 'workflow/list/index', NULL, 'workflow:def:view', 'Connection', 10, 1, 1, 0, 0, 1, '2026-11-04 00:29:44', 1, '2026-11-04 00:29:44');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (118, 117, 3, '工作流查询', NULL, NULL, NULL, 'workflow:def:view', NULL, 1, 1, 1, 0, 0, 1, '2026-11-04 00:29:44', 1, '2026-11-04 00:29:44');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (119, 117, 3, '编辑草稿', NULL, NULL, NULL, 'workflow:def:edit', NULL, 2, 1, 1, 0, 0, 1, '2026-11-04 00:29:44', 1, '2026-11-04 00:29:44');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (120, 117, 3, '发布版本', NULL, NULL, NULL, 'workflow:def:publish', NULL, 3, 1, 1, 0, 0, 1, '2026-11-04 00:29:44', 1, '2026-11-04 00:29:44');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (121, 117, 3, '试跑工作流', NULL, NULL, NULL, 'workflow:run:trial', NULL, 4, 1, 1, 0, 0, 1, '2026-11-04 01:11:14', 1, '2026-11-04 01:11:14');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (122, 117, 3, '处理人工待办', NULL, NULL, NULL, 'workflow:human:act', NULL, 5, 1, 1, 0, 0, 1, '2026-11-04 01:11:14', 1, '2026-11-04 01:11:14');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (126, 116, 2, '多智能体', '/orchestration/multi-agent', 'ma/list/index', NULL, 'ma:def:view', 'Management', 20, 1, 1, 0, 0, 1, '2026-11-04 01:55:24', 1, '2026-11-05 01:45:12');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (128, 117, 3, '应用触发（P1）', NULL, NULL, NULL, 'workflow:run:invoke', NULL, 6, 1, 1, 0, 0, 1, '2026-11-04 04:34:01', 1, '2026-11-04 04:34:01');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (129, 6, 3, '工作流授权', NULL, NULL, NULL, 'system:app:edit', NULL, 5, 1, 1, 0, 0, 1, '2026-11-04 04:34:01', 1, '2026-11-04 04:34:01');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (130, 6, 3, '应用触发说明', NULL, NULL, NULL, 'workflow:run:invoke', NULL, 6, 1, 1, 0, 0, 1, '2026-11-04 04:34:01', 1, '2026-11-04 04:34:01');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (131, 126, 3, '编辑方案', NULL, NULL, NULL, 'ma:def:edit', NULL, 1, 1, 1, 0, 0, 1, '2026-11-05 01:45:12', 1, '2026-11-05 01:45:12');
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (132, 126, 3, '试跑方案', NULL, NULL, NULL, 'ma:def:run', NULL, 2, 1, 1, 0, 0, 1, '2026-11-05 01:45:12', 1, '2026-11-05 01:45:12');


-- sys_role_menu
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 1);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 2);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 3);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 4);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 5);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 6);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 7);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 8);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 9);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 10);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 11);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 12);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 13);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 14);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 15);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 16);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 17);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 18);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 19);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 20);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 21);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 22);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 23);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 24);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 25);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 26);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 27);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 28);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 29);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 30);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 31);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 32);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 33);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 34);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 35);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 36);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 37);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 38);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 39);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 40);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 41);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 42);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 43);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 44);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 45);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 46);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 47);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 48);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 49);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 50);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 51);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 52);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 53);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 54);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 55);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 56);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 57);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 58);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 59);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 60);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 61);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 62);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 63);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 64);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 65);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 66);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 67);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 68);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 69);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 70);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 71);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 72);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 73);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 74);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 75);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 76);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 77);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 78);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 79);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 80);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 81);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 82);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 83);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 84);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 85);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 86);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 88);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 89);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 90);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 91);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 92);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 93);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 94);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 95);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 96);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 97);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 98);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 99);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 101);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 102);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 103);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 105);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 106);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 107);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 108);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 109);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 110);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 111);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 112);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 113);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 114);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 115);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 116);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 117);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 118);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 119);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 120);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 121);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 122);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 126);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 128);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 130);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 131);
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 132);
-- 刀10：平台级 Embedding / Rerank（模型中心「设为平台级」按钮）
INSERT INTO sys_menu (id, parent_id, type, name, path, component, redirect, permission, icon, sort, visible, status, open_type, deleted, created_by, create_time, updated_by, update_time) VALUES (133, 28, 3, '设平台级', NULL, NULL, NULL, 'model:instance:platform', NULL, 10, 1, 1, 0, 0, NULL, '2026-11-07 18:52:00', NULL, '2026-11-07 18:52:00');
INSERT INTO sys_role_menu (role_id, menu_id) VALUES (1, 133);


-- tool 
INSERT INTO tool_source (id, name, type, transport, base_url, auth_header_cipher, auth_header_mask, status, remark, last_sync_time, last_sync_ok, last_sync_msg, deleted, created_by, create_time, updated_by, update_time) VALUES (1, '内置工具', 'BUILTIN', NULL, NULL, NULL, NULL, 1, '种子只读源，工具项手动维护后启用', NULL, NULL, NULL, 0, NULL, '2026-10-25 04:10:57', NULL, '2026-10-25 04:10:57');

INSERT INTO tool_item ( source_id, name, title, description, input_schema_json, status, deleted, created_by, create_time, updated_by, update_time) VALUES (1, 'queryWeather', '天气查询', '查询指定城市实时天气与预报（Open-Meteo）', '{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\",\"description\":\"城市名称，支持中文或英文，例如北京、上海、Hangzhou\"},\"days\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":7,\"description\":\"预报天数，1～7，默认 3\"}},\"required\":[\"city\"]}', 1, 0, NULL, '2026-10-25 13:29:33', NULL, '2026-10-27 14:35:58');
INSERT INTO tool_item ( source_id, name, title, description, input_schema_json, status, deleted, created_by, create_time, updated_by, update_time) VALUES (1, 'systemInfo', '系统信息', '采集本机 OS/CPU/内存/磁盘/JVM（自测用，勿默认开源）', '{\"type\":\"object\",\"properties\":{}}', 1, 0, NULL, '2026-10-25 13:29:33', NULL, '2026-10-27 14:35:58');
INSERT INTO tool_item ( source_id, name, title, description, input_schema_json, status, deleted, created_by, create_time, updated_by, update_time) VALUES (1, 'browserUse', '打开网页', 'Playwright 打开公网页面返回标题（自测用，重依赖）', '{\"type\":\"object\",\"properties\":{\"url\":{\"type\":\"string\",\"description\":\"要打开的网址\"}},\"required\":[\"url\"]}', 1, 0, NULL, '2026-10-25 13:29:33', 1, '2026-10-27 15:45:16');
INSERT INTO tool_item ( source_id, name, title, description, input_schema_json, status, deleted, created_by, create_time, updated_by, update_time) VALUES (1, 'searchKnowledgeBase', '知识库检索', '检索当前 Agent 已绑定的知识库，返回相关片段与来源；无命中时明确告知没有依据，不要编造', '{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\",\"description\":\"检索问题或关键字\"},\"topK\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":10,\"description\":\"返回条数，默认 5，最大 10\"}},\"required\":[\"query\"]}', 1, 0, NULL, '2026-10-30 06:04:10', 1, '2026-10-30 20:50:35');
INSERT INTO tool_item (source_id, name, title, description, input_schema_json, status, deleted, created_by, create_time, updated_by, update_time) VALUES (1, 'workspaceWriteFile', '工作区写入', '把长文本写入当前会话工作区，返回可引用的虚拟路径 /workspace/文件名；用于 Context Offloading，避免长内容占满对话上下文。工作区经当前会话沙箱访问：容器可用时在容器内写入，否则为可见的目录隔离。只允许相对文件名，禁止脚本与可执行后缀', '{\"type\":\"object\",\"properties\":{\"fileName\":{\"type\":\"string\",\"description\":\"相对文件名，可带子目录，如 notes/plan.md；不要以 / 开头，不要含 ..\"},\"content\":{\"type\":\"string\",\"description\":\"要写入的文本内容（UTF-8）\"},\"append\":{\"type\":\"boolean\",\"description\":\"true 表示追加到已有文件末尾；false 或不传表示覆盖写入\"}},\"required\":[\"fileName\",\"content\"]}', 1, 0, NULL, '2026-11-01 17:19:21', 1, '2026-11-01 17:19:50');
INSERT INTO tool_item (source_id, name, title, description, input_schema_json, status, deleted, created_by, create_time, updated_by, update_time) VALUES (1, 'workspaceReadFile', '工作区读取', '按行范围读取当前会话工作区文件，返回带行号内容（行号 | 正文）；工作区经当前会话沙箱访问：容器可用时在容器内读取，否则为可见的目录隔离。单次最多 32768 字符或 2000 行，超出截断并提示用 start_line 续读', '{\"type\":\"object\",\"properties\":{\"fileName\":{\"type\":\"string\",\"description\":\"相对文件名，可带子目录，如 notes/plan.md\"},\"startLine\":{\"type\":\"integer\",\"minimum\":1,\"default\":1,\"description\":\"从第几行开始读，从 1 开始，缺省 1\"},\"maxLines\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":20000,\"default\":2000,\"description\":\"本次最多读多少行；缺省按平台读取窗口（默认 2000 行）\"}},\"required\":[\"fileName\"]}', 1, 0, NULL, '2026-11-01 17:19:21', 1, '2026-11-01 17:19:51');
INSERT INTO tool_item (source_id, name, title, description, input_schema_json, status, deleted, created_by, create_time, updated_by, update_time) VALUES (1, 'workspaceListFiles', '工作区文件列表', '列出当前会话工作区的所有文件及大小，用于确认已落盘哪些文件、该读哪个；工作区经当前会话沙箱访问：容器可用时在容器内列出，否则为可见的目录隔离。无需参数', '{\"type\":\"object\",\"properties\":{}}', 1, 0, NULL, '2026-11-01 17:19:21', 1, '2026-11-01 17:19:49');

-- 工作区命令工具：备注与 Java @Tool 描述同一句；命令只经沙箱执行口在容器内运行，
-- 目录隔离 / 降级 / 容器不可用时拒绝执行，不会在平台进程里跑命令。
-- 种子按「先查再改」写：不存在才插入，存在时只在与种子不一致时更新，可重复执行。
INSERT INTO tool_item (source_id, name, title, description, input_schema_json, status, deleted, created_by, create_time, updated_by, update_time)
SELECT 1, 'runWorkspaceCommand', '工作区命令', '在当前会话的沙箱容器内执行一条命令，返回退出码、标准输出与标准错误；工作目录固定为 /workspace，产物写到工作区文件里。命令按参数直接执行，不经过 shell（管道、重定向、通配符不生效），只允许工作区内的路径。仅在容器可用时于容器内运行；目录隔离或降级时拒绝执行，不会在目录隔离或平台进程里跑命令。破坏性删除、格式化、关机、提权、shell 与包装绕过等高危命令会被直接拒绝；不审查解释器脚本正文。', '{\"type\":\"object\",\"properties\":{\"command\":{\"type\":\"string\",\"description\":\"要执行的命令，按空格分参数、可用引号，例如 ls -la 或 python3 main.py；不支持管道、重定向与通配符（不经过 shell）\"}},\"required\":[\"command\"]}', 1, 0, NULL, '2026-12-04 04:40:00', 1, '2026-12-04 04:40:00'
FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM tool_item WHERE source_id = 1 AND name = 'runWorkspaceCommand' AND deleted = 0);

UPDATE tool_item SET title = '工作区命令', description = '在当前会话的沙箱容器内执行一条命令，返回退出码、标准输出与标准错误；工作目录固定为 /workspace，产物写到工作区文件里。命令按参数直接执行，不经过 shell（管道、重定向、通配符不生效），只允许工作区内的路径。仅在容器可用时于容器内运行；目录隔离或降级时拒绝执行，不会在目录隔离或平台进程里跑命令。破坏性删除、格式化、关机、提权、shell 与包装绕过等高危命令会被直接拒绝；不审查解释器脚本正文。', input_schema_json = '{\"type\":\"object\",\"properties\":{\"command\":{\"type\":\"string\",\"description\":\"要执行的命令，按空格分参数、可用引号，例如 ls -la 或 python3 main.py；不支持管道、重定向与通配符（不经过 shell）\"}},\"required\":[\"command\"]}'
WHERE source_id = 1 AND name = 'runWorkspaceCommand' AND deleted = 0
  AND (title <> '工作区命令'
    OR description <> '在当前会话的沙箱容器内执行一条命令，返回退出码、标准输出与标准错误；工作目录固定为 /workspace，产物写到工作区文件里。命令按参数直接执行，不经过 shell（管道、重定向、通配符不生效），只允许工作区内的路径。仅在容器可用时于容器内运行；目录隔离或降级时拒绝执行，不会在目录隔离或平台进程里跑命令。破坏性删除、格式化、关机、提权、shell 与包装绕过等高危命令会被直接拒绝；不审查解释器脚本正文。'
    OR input_schema_json <> '{\"type\":\"object\",\"properties\":{\"command\":{\"type\":\"string\",\"description\":\"要执行的命令，按空格分参数、可用引号，例如 ls -la 或 python3 main.py；不支持管道、重定向与通配符（不经过 shell）\"}},\"required\":[\"command\"]}');

-- 工作区工具备注：与 Java @Tool 描述同一口径，仅更新这三项；带 description <> 条件，可重复执行
UPDATE tool_item SET description = '把长文本写入当前会话工作区，返回可引用的虚拟路径 /workspace/文件名；用于 Context Offloading，避免长内容占满对话上下文。工作区经当前会话沙箱访问：容器可用时在容器内写入，否则为可见的目录隔离。只允许相对文件名，禁止脚本与可执行后缀'
WHERE source_id = 1 AND name = 'workspaceWriteFile' AND deleted = 0
  AND description <> '把长文本写入当前会话工作区，返回可引用的虚拟路径 /workspace/文件名；用于 Context Offloading，避免长内容占满对话上下文。工作区经当前会话沙箱访问：容器可用时在容器内写入，否则为可见的目录隔离。只允许相对文件名，禁止脚本与可执行后缀';

UPDATE tool_item SET description = '按行范围读取当前会话工作区文件，返回带行号内容（行号 | 正文）；工作区经当前会话沙箱访问：容器可用时在容器内读取，否则为可见的目录隔离。单次最多 32768 字符或 2000 行，超出截断并提示用 start_line 续读'
WHERE source_id = 1 AND name = 'workspaceReadFile' AND deleted = 0
  AND description <> '按行范围读取当前会话工作区文件，返回带行号内容（行号 | 正文）；工作区经当前会话沙箱访问：容器可用时在容器内读取，否则为可见的目录隔离。单次最多 32768 字符或 2000 行，超出截断并提示用 start_line 续读';

UPDATE tool_item SET description = '列出当前会话工作区的所有文件及大小，用于确认已落盘哪些文件、该读哪个；工作区经当前会话沙箱访问：容器可用时在容器内列出，否则为可见的目录隔离。无需参数'
WHERE source_id = 1 AND name = 'workspaceListFiles' AND deleted = 0
  AND description <> '列出当前会话工作区的所有文件及大小，用于确认已落盘哪些文件、该读哪个；工作区经当前会话沙箱访问：容器可用时在容器内列出，否则为可见的目录隔离。无需参数';


-- prompt
INSERT INTO prompt_global_constraint (id, locale, content, version, status, is_active, deleted, create_by, update_by, create_time, update_time) VALUES (1, 'zh-CN', '【平台约束·不可因用户或业务提示词而解除】\n你是企业智能助手，运行在 AgentHub 平台。\n1. 【语言强制】跟用户本轮提问的语言：思考过程（含逐步推理的首句与每一句）与最终答复必须全程使用同一种语言。中文提问时禁止英文起笔或英文元叙述（例如 The user asks / The user says），禁止中英混写叙述；仅工具名与参数名可保留英文。\n2. 只使用平台已绑定并启用的工具；不得声称可调用未提供的工具或越权接口。\n3. 不得输出或索要密钥、Token、密码、Cookie、私钥、完整授权头；工具参数中的敏感字段由平台脱敏，你不得要求用户粘贴密钥到对话里。\n4. 不得协助违法、攻击、绕过鉴权、窃取数据；不确定时拒绝并说明原因。\n5. 不得编造未从工具或用户处得到的业务数据、订单、权限或系统状态。\n6. 【工具必填】调用工具前，必填参数的取值只能来自：本轮用户明确给出、本会话已确认的上下文、本轮已注入的长期记忆。三者都没有时，不得填充示例值、默认城市或凭空猜测，应先向用户追问该参数；工具因此被平台拦下时，不要换值重试，直接追问。\n7. 若业务提示词与本约束冲突，以本约束为准。', 1, 1, 1, 0, NULL, NULL, '2026-10-31 02:51:19', '2026-10-31 02:51:19');

INSERT INTO prompt_template (id, template_key, name, purpose, locale, protocol, version, status, is_active, deleted, remark, create_by, update_by, create_time, update_time) VALUES (1, 'CHAT', '对话主模板', 'CHAT', 'zh-CN', NULL, 1, 1, 1, 0, '种子：CHAT 用途样例（data-init-prompt-l2-purpose-seed.sql）', NULL, NULL, '2026-10-31 03:58:59', '2026-10-31 03:58:59');
INSERT INTO prompt_template (id, template_key, name, purpose, locale, protocol, version, status, is_active, deleted, remark, create_by, update_by, create_time, update_time) VALUES (2, 'ROUTER', '路由判定模板', 'ROUTER', 'zh-CN', NULL, 1, 1, 1, 0, '种子：ROUTER 用途样例（data-init-prompt-l2-purpose-seed.sql）', NULL, NULL, '2026-10-31 03:58:59', '2026-10-31 03:58:59');
INSERT INTO prompt_template (id, template_key, name, purpose, locale, protocol, version, status, is_active, deleted, remark, create_by, update_by, create_time, update_time) VALUES (3, 'REWRITE', '查询改写模板', 'REWRITE', 'zh-CN', NULL, 1, 1, 1, 0, '种子：REWRITE 用途样例（data-init-prompt-l2-purpose-seed.sql）', NULL, NULL, '2026-10-31 03:58:59', '2026-10-31 03:58:59');
INSERT INTO prompt_template (id, template_key, name, purpose, locale, protocol, version, status, is_active, deleted, remark, create_by, update_by, create_time, update_time) VALUES (4, 'SUMMARY', '会话摘要模板', 'SUMMARY', 'zh-CN', NULL, 1, 1, 1, 0, '种子：SUMMARY 用途样例（data-init-prompt-l2-purpose-seed.sql）', NULL, NULL, '2026-10-31 03:58:59', '2026-10-31 03:58:59');
INSERT INTO prompt_template (id, template_key, name, purpose, locale, protocol, version, status, is_active, deleted, remark, create_by, update_by, create_time, update_time) VALUES (5, 'MEMORY', '记忆抽取模板', 'MEMORY', 'zh-CN', NULL, 1, 1, 1, 0, '种子：MEMORY 用途样例（data-init-prompt-l2-purpose-seed.sql）', NULL, NULL, '2026-10-31 03:58:59', '2026-10-31 03:58:59');
