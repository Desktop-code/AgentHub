-- =============================================================================
-- AgentHub · 表结构初始化（唯一一份建表脚本）
-- 文件：sql/agenthub.sql
--
-- 【定位】
--   新库三份正式初始化脚本的第 1 份：本文件 → sql/data-init.sql → sql/data-init-agent.sql
--   本文件**只建表与索引，不含任何业务行**；业务数据全部在后两份里。
--   测试 / 演示另有一份可选脚本 sql/data-init-test-tmp.sql（新库不跑也能对话）。
--
-- 【已含全部结构增量】
--   本文件是现库结构的完整快照，已包含 sql/schema-delta-*.sql 的全部表 / 列 / 索引
--   （avatar_config、platform_locked / embedding_dim / platform_slot、
--    ma_def.is_reception_default / reception_slot、ma_candidate.target_type /
--    ma_def_id / workflow_def_id、agent_run_session.entry_channel 等）。
--   新库**不需要**再单独跑任何增量脚本。
--   存量库升级：**对照**本文件的表 / 列 / 索引人工补齐缺项；本文件含 DROP，**禁止**在旧库重跑，
--   不能拿建表脚本当升级脚本；结构增量脚本以后单独出，未出之前只做人工对照。
--
-- 【执行口径】
--   ⚠ 本文件含 DROP TABLE IF EXISTS，**只用于新库或整库重建**。
--   已初始化的库执行会清表；禁止在生产 / 有数据的库上直接跑。
--   MySQL 5.7+（兼容 8.0），禁止 8.0-only 语法。
--
-- 【脱敏】各表 AUTO_INCREMENT 统一归 1，不反映任何真实数据量；
--   表内只有结构，没有任何业务数据 INSERT（业务数据见 data-init*.sql）。
--
-- 【字符集 / 排序规则】全库统一 utf8mb4 + utf8mb4_general_ci（含表级与列级）。
--   Compose MySQL 的 collation-server 必须同为 utf8mb4_general_ci，避免空库首启
--   时临时表 / 连接排序规则与表列混用触发 ERROR 1267。
-- =============================================================================

SET NAMES utf8mb4 COLLATE utf8mb4_general_ci;
SET FOREIGN_KEY_CHECKS = 0;

-- ----------------------------
-- Table structure for agent_def
-- ----------------------------
DROP TABLE IF EXISTS `agent_def`;
CREATE TABLE `agent_def`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `name` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '展示名',
  `code` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '业务编码（未删范围内唯一，应用层校验）',
  `description` varchar(1000) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '简介',
  `avatar_config` json NULL COMMENT '形象配置：preset{icon,color} 或 custom{url}',
  `run_mode` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT 'REACT / ROUTER',
  `system_prompt` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '系统提示词；ROUTER 父节点也可写路由说明',
  `prompt_template_id` bigint(20) NULL DEFAULT NULL COMMENT 'CHAT 引用 L2 模板 id',
  `template_version` int(11) NULL DEFAULT NULL COMMENT '钉死的 L2 版本号',
  `prompt_override_json` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT 'L3 soft 覆盖 JSON：seg_key->文案',
  `prompt_extra` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT 'L3 追加区（append-only，不可覆盖锁定段）',
  `timeout_ms` bigint(20) NULL DEFAULT NULL COMMENT '整次墙钟上限ms，空=跟YAML',
  `max_rounds` int(11) NULL DEFAULT NULL COMMENT 'ReAct最大轮数，空=跟YAML',
  `tool_timeout_ms` bigint(20) NULL DEFAULT NULL COMMENT '单tool超时ms，空=跟YAML',
  `tool_max_retries` int(11) NULL DEFAULT NULL COMMENT '单tool最大重试，空=跟YAML',
  `max_tool_calls` int(11) NULL DEFAULT NULL COMMENT '单次运行最大tool次数，空=跟YAML',
  `llm_timeout_ms` bigint(20) NULL DEFAULT NULL COMMENT '单次LLM读超时ms，空=跟YAML',
  `max_llm_calls` int(11) NULL DEFAULT NULL COMMENT '单次运行最大LLM次数，空=跟YAML',
  `consecutive_fail_abort` int(11) NULL DEFAULT NULL COMMENT '连续失败N次熔断，空=跟YAML',
  `tool_result_max_chars` int(11) NULL DEFAULT NULL COMMENT '工具结果回灌上限字符，空=跟YAML',
  `runtime_config_json` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '运行配置JSON：multiIntentEnabled/answerMode/maxRouteChildren等',
  `input_schema_json` json NULL COMMENT '入参声明JSON：顶层 properties/required，键即 $.input 字段',
  `status` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1正常 0停用',
  `allow_orchestrated` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1允许被编排挂为子 0禁止',
  `remark` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '备注',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人用户ID',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人用户ID',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_code`(`code`) USING BTREE,
  INDEX `idx_run_mode`(`run_mode`) USING BTREE,
  INDEX `idx_status`(`status`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE,
  INDEX `idx_allow_orchestrated`(`allow_orchestrated`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'Agent 定义' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for agent_kb_bind
-- ----------------------------
DROP TABLE IF EXISTS `agent_kb_bind`;
CREATE TABLE `agent_kb_bind`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `tenant_id` bigint(20) NOT NULL DEFAULT 0 COMMENT '租户',
  `agent_id` bigint(20) NOT NULL COMMENT 'agent_def.id',
  `kb_id` bigint(20) NOT NULL COMMENT 'rag_knowledge_base.id',
  `status` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1启用 0停用；停用后不进运行时检索',
  `overrides_json` varchar(1000) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '检索覆盖项 JSON，可空',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人用户ID',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人用户ID',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_agent`(`agent_id`) USING BTREE,
  INDEX `idx_kb`(`kb_id`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'Agent 知识库绑定' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for agent_model_bind
-- ----------------------------
DROP TABLE IF EXISTS `agent_model_bind`;
CREATE TABLE `agent_model_bind`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `agent_id` bigint(20) NOT NULL COMMENT 'agent_def.id',
  `model_instance_id` bigint(20) NOT NULL COMMENT 'model_instance.id',
  `purpose` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '用途槽；CHAT/ROUTER/REWRITE/SUMMARY/MEMORY/…；空则跟实例；每槽≤3；priority 越小越先',
  `prompt_template_id` bigint(20) NULL DEFAULT NULL COMMENT '非CHAT 用途引用 L2 模板 id',
  `template_version` int(11) NULL DEFAULT NULL COMMENT '钉死的 L2 版本号',
  `prompt_override_json` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT 'L3 soft 覆盖 JSON',
  `prompt_extra` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT 'L3 追加区，可空',
  `priority` int(11) NOT NULL DEFAULT 100 COMMENT '同 Agent 内优先级，越小越优先',
  `status` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1正常 0停用',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人用户ID',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人用户ID',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_agent_id`(`agent_id`) USING BTREE,
  INDEX `idx_model_instance_id`(`model_instance_id`) USING BTREE,
  INDEX `idx_status`(`status`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'Agent 模型绑定' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for agent_route
-- ----------------------------
DROP TABLE IF EXISTS `agent_route`;
CREATE TABLE `agent_route`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `parent_agent_id` bigint(20) NOT NULL COMMENT '父 agent_def.id（须为 ROUTER）',
  `child_agent_id` bigint(20) NOT NULL COMMENT '子 agent_def.id（建议 REACT）',
  `route_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '路由键/意图标签，可空则靠父 system_prompt 模型路由',
  `intent` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '意图说明（展示/规则匹配辅助）',
  `sort_order` int(11) NOT NULL DEFAULT 0 COMMENT '排序，越小越靠前',
  `status` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1正常 0停用',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人用户ID',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人用户ID',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_parent_agent_id`(`parent_agent_id`) USING BTREE,
  INDEX `idx_child_agent_id`(`child_agent_id`) USING BTREE,
  INDEX `idx_status`(`status`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'Router 子 Agent 路由配置' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for agent_run_event
-- ----------------------------
DROP TABLE IF EXISTS `agent_run_event`;
CREATE TABLE `agent_run_event`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `session_id` bigint(20) NOT NULL COMMENT 'agent_run_session.id',
  `seq` int(11) NOT NULL COMMENT '会话内序号，从 1 递增',
  `event_type` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT 'user / assistant / tool / route / system / error',
  `summary` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '步骤摘要或截断正文；禁止密钥',
  `content_text` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '展示正文（助手Markdown/推理/工具结果摘要）；禁止密钥',
  `token_prompt` int(11) NULL DEFAULT NULL COMMENT '可选 prompt token',
  `token_completion` int(11) NULL DEFAULT NULL COMMENT '可选 completion token',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_session_id`(`session_id`) USING BTREE,
  INDEX `idx_session_seq`(`session_id`, `seq`) USING BTREE,
  INDEX `idx_event_type`(`event_type`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'Agent 试跑步骤事件摘要' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for agent_run_idempotency
-- ----------------------------
DROP TABLE IF EXISTS `agent_run_idempotency`;
CREATE TABLE `agent_run_idempotency`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `session_id` bigint(20) NOT NULL COMMENT 'agent_run_session.id',
  `idem_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '客户端幂等键（Header Idempotency-Key）',
  `fingerprint` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '请求内容指纹 SHA-256（正文 + 图片）',
  `state` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'RUNNING' COMMENT 'RUNNING执行中 / SUCCESS成功 / FAILED失败',
  `run_status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '本轮 MessageResp.status，仅终态有值',
  `assistant_preview` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '本轮助手预览（已脱敏截断），重放用',
  `error_summary` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '本轮错误摘要（已脱敏截断）',
  `plan_pending` tinyint(4) NOT NULL DEFAULT 0 COMMENT '1=本轮停在计划待批准',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '状态刷新时间（陈旧判定依据）',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_session_idem`(`session_id`, `idem_key`) USING BTREE,
  INDEX `idx_state_update`(`state`, `update_time`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '发消息幂等占位与终态' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for agent_run_session
-- ----------------------------
DROP TABLE IF EXISTS `agent_run_session`;
CREATE TABLE `agent_run_session`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `agent_id` bigint(20) NULL DEFAULT NULL COMMENT 'agent_def.id（开跑时快照）；虚拟根试跑为空',
  `ma_def_id` bigint(20) NULL DEFAULT NULL COMMENT 'ma_def.id；虚拟根试跑归属（绑根会话可空）',
  `entry_channel` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'DEBUG' COMMENT '入口渠道：WORKBENCH 工作台对话 / DEBUG 控制台调试',
  `reception_ma_id` bigint(20) NULL DEFAULT NULL COMMENT '建会话时的默认接待方案快照 ma_def.id',
  `sticky_route_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '刀3 路由沿用：上次命中的 route_key；本刀不读写',
  `sticky_agent_id` bigint(20) NULL DEFAULT NULL COMMENT '刀3 路由沿用：上次命中的子 Agent；本刀不读写',
  `run_mode` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '开跑时快照：REACT / ROUTER',
  `user_id` bigint(20) NOT NULL COMMENT '平台用户 sys_user.id',
  `status` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'RUNNING' COMMENT 'RUNNING / SUCCESS / FAILED / CANCELLED',
  `start_time` datetime NOT NULL COMMENT '开始时间',
  `end_time` datetime NULL DEFAULT NULL COMMENT '结束时间',
  `message_count` int(11) NOT NULL DEFAULT 0 COMMENT '消息/轮次计数（可选维护）',
  `session_title` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '会话标题：异步生成或用户手改；NULL/空=尚未生成',
  `title_source` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT 'AUTO' COMMENT '标题来源：AUTO 自动生成 / MANUAL 用户手改（禁止被自动覆盖）',
  `last_msg_preview` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '最近一条消息短预览；禁止密钥',
  `error_summary` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '失败摘要；禁止密钥/堆栈全文',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人用户ID（通常=user_id）',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人用户ID',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_agent_id`(`agent_id`) USING BTREE,
  INDEX `idx_user_id`(`user_id`) USING BTREE,
  INDEX `idx_status`(`status`) USING BTREE,
  INDEX `idx_start_time`(`start_time`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE,
  INDEX `idx_run_session_ma`(`ma_def_id`, `start_time`) USING BTREE,
  INDEX `idx_run_session_channel`(`entry_channel`, `user_id`, `start_time`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'Agent 试跑会话元数据' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for agent_skill_bind
-- ----------------------------
DROP TABLE IF EXISTS `agent_skill_bind`;
CREATE TABLE `agent_skill_bind`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `agent_id` bigint(20) NOT NULL COMMENT 'agent_def.id',
  `skill_id` bigint(20) NOT NULL COMMENT 'skill_def.id',
  `status` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1正常 0停用',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人用户ID',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人用户ID',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_agent_id`(`agent_id`) USING BTREE,
  INDEX `idx_skill_id`(`skill_id`) USING BTREE,
  INDEX `idx_status`(`status`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'Agent Skill 绑定' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for agent_tool_bind
-- ----------------------------
DROP TABLE IF EXISTS `agent_tool_bind`;
CREATE TABLE `agent_tool_bind`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `agent_id` bigint(20) NOT NULL COMMENT 'agent_def.id',
  `tool_item_id` bigint(20) NOT NULL COMMENT 'tool_item.id',
  `status` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1正常 0停用',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人用户ID',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人用户ID',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_agent_id`(`agent_id`) USING BTREE,
  INDEX `idx_tool_item_id`(`tool_item_id`) USING BTREE,
  INDEX `idx_status`(`status`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'Agent 工具绑定' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for app_workflow_grant
-- ----------------------------
DROP TABLE IF EXISTS `app_workflow_grant`;
CREATE TABLE `app_workflow_grant`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `app_id` bigint(20) NOT NULL COMMENT 'sys_app.id',
  `workflow_def_id` bigint(20) NOT NULL COMMENT 'workflow_def.id',
  `release_id` bigint(20) NULL DEFAULT NULL COMMENT '空=跟随默认发布指针；非空=钉死该版本',
  `status` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1启用 0停用（停用后入站拒绝）',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_app_workflow`(`app_id`, `workflow_def_id`) USING BTREE,
  INDEX `idx_workflow`(`workflow_def_id`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '应用-工作流触发授权' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for billing_price_rule
-- ----------------------------
DROP TABLE IF EXISTS `billing_price_rule`;
CREATE TABLE `billing_price_rule`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `model_instance_id` bigint(20) NULL DEFAULT NULL COMMENT '空=默认规则',
  `name` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL,
  `price_prompt` decimal(12, 6) NOT NULL DEFAULT 0.000000,
  `price_completion` decimal(12, 6) NOT NULL DEFAULT 0.000000,
  `currency` varchar(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'CNY',
  `effective_from` datetime NOT NULL,
  `effective_to` datetime NULL DEFAULT NULL,
  `status` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1正常 0停用',
  `remark` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  `deleted` tinyint(4) NOT NULL DEFAULT 0,
  `created_by` bigint(20) NULL DEFAULT NULL,
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL,
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_model_instance_id`(`model_instance_id`) USING BTREE,
  INDEX `idx_status`(`status`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'Token 单价规则' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for billing_token_daily
-- ----------------------------
DROP TABLE IF EXISTS `billing_token_daily`;
CREATE TABLE `billing_token_daily`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `biz_date` date NOT NULL COMMENT '业务日',
  `agent_id` bigint(20) NULL DEFAULT NULL,
  `model_instance_id` bigint(20) NULL DEFAULT NULL,
  `app_id` bigint(20) NULL DEFAULT NULL COMMENT '一期可空',
  `channel` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'CONSOLE',
  `token_prompt` bigint(20) NOT NULL DEFAULT 0,
  `token_completion` bigint(20) NOT NULL DEFAULT 0,
  `token_total` bigint(20) NOT NULL DEFAULT 0,
  `amount` decimal(14, 4) NULL DEFAULT NULL,
  `currency` varchar(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  `status` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1正常 0停用',
  `deleted` tinyint(4) NOT NULL DEFAULT 0,
  `created_by` bigint(20) NULL DEFAULT NULL,
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL,
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_biz_date`(`biz_date`) USING BTREE,
  INDEX `idx_agent_model`(`agent_id`, `model_instance_id`) USING BTREE,
  INDEX `idx_app_id`(`app_id`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'Token 日汇总' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for billing_token_ledger
-- ----------------------------
DROP TABLE IF EXISTS `billing_token_ledger`;
CREATE TABLE `billing_token_ledger`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `biz_date` date NOT NULL COMMENT '业务日（Asia/Shanghai）',
  `agent_id` bigint(20) NULL DEFAULT NULL COMMENT 'agent_def.id',
  `model_instance_id` bigint(20) NULL DEFAULT NULL COMMENT 'model_instance.id',
  `app_id` bigint(20) NULL DEFAULT NULL COMMENT 'sys_app.id；一期可空，授权补全后再强约束',
  `session_id` bigint(20) NULL DEFAULT NULL COMMENT '可选关联 agent_run_session.id',
  `channel` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'CONSOLE' COMMENT 'CONSOLE / APP_API',
  `token_prompt` int(11) NOT NULL DEFAULT 0 COMMENT 'prompt tokens',
  `token_completion` int(11) NOT NULL DEFAULT 0 COMMENT 'completion tokens',
  `token_total` int(11) NOT NULL DEFAULT 0 COMMENT '合计',
  `unit_price_prompt` decimal(12, 6) NULL DEFAULT NULL COMMENT '可选单价快照',
  `unit_price_completion` decimal(12, 6) NULL DEFAULT NULL COMMENT '可选单价快照',
  `amount` decimal(14, 4) NULL DEFAULT NULL COMMENT '可选金额',
  `currency` varchar(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '如 CNY/USD',
  `status` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1正常 0作废',
  `remark` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '备注',
  `dedupe_key` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '业务唯一键；同一次计费事件只允许一条流水；NULL=不参与去重',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `created_by` bigint(20) NULL DEFAULT NULL,
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL,
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_ledger_dedupe`(`dedupe_key`) USING BTREE,
  INDEX `idx_biz_date`(`biz_date`) USING BTREE,
  INDEX `idx_agent_id`(`agent_id`) USING BTREE,
  INDEX `idx_model_instance_id`(`model_instance_id`) USING BTREE,
  INDEX `idx_app_id`(`app_id`) USING BTREE,
  INDEX `idx_session_id`(`session_id`) USING BTREE,
  INDEX `idx_channel`(`channel`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'Token 计量流水' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for eval_case
-- ----------------------------
DROP TABLE IF EXISTS `eval_case`;
CREATE TABLE `eval_case`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `suite_id` bigint(20) NOT NULL COMMENT 'eval_suite.id',
  `suite_version` int(11) NOT NULL COMMENT '钉死的套件版本',
  `case_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '套件版本内用例键',
  `title` varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '标题',
  `target_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'AGENT' COMMENT '被测对象类型：AGENT|MA|WORKFLOW',
  `tags_json` json NULL COMMENT '标签数组',
  `input_json` json NOT NULL COMMENT '输入：message/locale/cache_policy 等',
  `expect_json` json NULL COMMENT '期望：reference/expect_tools 等',
  `assertions_json` json NULL COMMENT 'RuleScorer 断言列表',
  `scoring_json` json NULL COMMENT 'OpenJudge 等打分覆盖',
  `enabled` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1启用 0停用',
  `sort_order` int(11) NOT NULL DEFAULT 0 COMMENT '展示与执行序，越小越前',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `create_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人',
  `update_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_suite_ver_case`(`suite_id`, `suite_version`, `case_key`) USING BTREE,
  INDEX `idx_suite_id`(`suite_id`) USING BTREE,
  INDEX `idx_suite_ver`(`suite_id`, `suite_version`) USING BTREE,
  INDEX `idx_enabled`(`enabled`, `deleted`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '评测用例（按 suite_version 钉死）' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for eval_online_score
-- ----------------------------
DROP TABLE IF EXISTS `eval_online_score`;
CREATE TABLE `eval_online_score`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `tenant_id` bigint(20) NOT NULL COMMENT '租户',
  `session_id` bigint(20) NOT NULL COMMENT 'agent_run_session.id',
  `trace_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '这次调用追踪',
  `target_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'AGENT' COMMENT '被测对象类型：AGENT|MA|WORKFLOW',
  `target_id` bigint(20) NULL DEFAULT NULL COMMENT '被测对象主键',
  `verdict` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT 'PASS|FAIL|ERROR',
  `rule_passed` tinyint(4) NULL DEFAULT NULL COMMENT '通用硬检查是否通过',
  `fail_reasons_json` json NULL COMMENT '失败原因数组',
  `checks_json` json NULL COMMENT '通用检查明细',
  `input_json` json NULL COMMENT '当时原始输入；多轮含前文 turns',
  `has_artifact` tinyint(4) NULL DEFAULT NULL COMMENT '是否留下产物文件',
  `latency_ms` int(11) NULL DEFAULT NULL COMMENT '这次调用耗时毫秒',
  `llm_call_count` int(11) NULL DEFAULT NULL COMMENT '模型调用次数',
  `tool_call_count` int(11) NULL DEFAULT NULL COMMENT '工具调用次数',
  `error_message` varchar(1024) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '打分自身失败说明',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `finished_time` datetime NULL DEFAULT NULL COMMENT '这次调用终态时间',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '打分写入时间',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_trace_id`(`trace_id`) USING BTREE,
  INDEX `idx_tenant_finished`(`tenant_id`, `finished_time`) USING BTREE,
  INDEX `idx_tenant_target`(`tenant_id`, `target_type`, `target_id`) USING BTREE,
  INDEX `idx_session`(`session_id`) USING BTREE,
  INDEX `idx_verdict`(`verdict`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '对话页一轮结束后的线上打分' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for eval_result
-- ----------------------------
DROP TABLE IF EXISTS `eval_result`;
CREATE TABLE `eval_result`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `tenant_id` bigint(20) NOT NULL COMMENT '租户（冗余便于隔离查询）',
  `run_id` bigint(20) NOT NULL COMMENT 'eval_run.id',
  `case_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '对应 eval_case.case_key',
  `case_id` bigint(20) NULL DEFAULT NULL COMMENT '可选钉死 eval_case.id',
  `sort_order` int(11) NOT NULL DEFAULT 0,
  `verdict` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'PASS|FAIL|ERROR|SKIPPED|PENDING_ASSERT；未跑完可空',
  `repeat_summary` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'ALWAYS_PASS|PARTIAL_PASS|NEVER_PASS|PENDING_ASSERT；未跑完可空',
  `rule_passed` tinyint(4) NULL DEFAULT NULL,
  `openjudge_status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'OK|SKIPPED|ERROR|DISABLED',
  `scores_json` json NULL COMMENT '规则明细 + openjudge',
  `artifact_summary_json` json NULL COMMENT '终答摘要/工具/usage',
  `repeats_json` json NULL COMMENT '每一次重复的判定、输入、实际输出和调用追踪',
  `session_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '现网试跑会话 id',
  `trace_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  `cache_hit` tinyint(4) NULL DEFAULT NULL,
  `prompt_breakdown_json` json NULL,
  `latency_ms` int(11) NULL DEFAULT NULL,
  `assertion_details_json` json NULL,
  `openjudge_raw_json` json NULL COMMENT '原始 grader；可截断',
  `error_message` varchar(1024) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  `deleted` tinyint(4) NOT NULL DEFAULT 0,
  `started_time` datetime NULL DEFAULT NULL,
  `finished_time` datetime NULL DEFAULT NULL,
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_run_case`(`run_id`, `case_key`) USING BTREE,
  INDEX `idx_tenant_run`(`tenant_id`, `run_id`) USING BTREE,
  INDEX `idx_run_verdict`(`run_id`, `verdict`) USING BTREE,
  INDEX `idx_session`(`session_id`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '评测单 case 结果' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for eval_run
-- ----------------------------
DROP TABLE IF EXISTS `eval_run`;
CREATE TABLE `eval_run`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `tenant_id` bigint(20) NOT NULL COMMENT '租户',
  `suite_id` bigint(20) NOT NULL COMMENT 'eval_suite.id',
  `suite_version` int(11) NOT NULL COMMENT '钉死的套件版本',
  `target_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'AGENT' COMMENT '被测对象类型：AGENT|MA|WORKFLOW',
  `target_id` bigint(20) NULL DEFAULT NULL COMMENT '被测对象主键',
  `agent_id` bigint(20) NULL DEFAULT NULL COMMENT '被测 Agent；方案/工作流跑批可空',
  `agent_snapshot_hash` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '绑定/L3/runtime/模型槽指纹',
  `status` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING|RUNNING|CANCELING|SUCCEEDED|FAILED|PARTIAL',
  `gate_passed` tinyint(4) NULL DEFAULT NULL COMMENT '规则门禁总结果；跑完前可空',
  `total_cases` int(11) NOT NULL DEFAULT 0 COMMENT '计划用例数',
  `repeat_count` int(11) NOT NULL DEFAULT 1 COMMENT '同一条用例重复次数；未指定为 1',
  `passed` int(11) NOT NULL DEFAULT 0,
  `failed` int(11) NOT NULL DEFAULT 0,
  `errored` int(11) NOT NULL DEFAULT 0,
  `skipped` int(11) NOT NULL DEFAULT 0,
  `openjudge_enabled` tinyint(4) NOT NULL DEFAULT 0 COMMENT '本次是否启用 OpenJudge',
  `config_json` json NULL COMMENT '本次覆盖配置快照',
  `report_path` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '报告落盘路径',
  `report_json` json NULL COMMENT '机读报告（可后写）',
  `trigger_user_id` bigint(20) NULL DEFAULT NULL COMMENT '触发人',
  `error_message` varchar(1024) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '基础设施级错误',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `create_by` bigint(20) NULL DEFAULT NULL,
  `update_by` bigint(20) NULL DEFAULT NULL,
  `started_time` datetime NULL DEFAULT NULL COMMENT '进入 RUNNING 时间',
  `finished_time` datetime NULL DEFAULT NULL COMMENT '终态时间',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_tenant_status`(`tenant_id`, `status`, `deleted`) USING BTREE,
  INDEX `idx_suite_ver`(`suite_id`, `suite_version`) USING BTREE,
  INDEX `idx_agent`(`agent_id`) USING BTREE,
  INDEX `idx_create_time`(`create_time`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '评测批跑' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for eval_suite
-- ----------------------------
DROP TABLE IF EXISTS `eval_suite`;
CREATE TABLE `eval_suite`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `tenant_id` bigint(20) NOT NULL COMMENT '租户；平台内置样例可用 0（只读语义由应用保证）',
  `suite_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '租户内逻辑键',
  `name` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '中文名',
  `description` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '说明',
  `current_version` int(11) NOT NULL DEFAULT 1 COMMENT '当前版本号',
  `default_config_json` json NULL COMMENT '默认 scorer/并发/超时等',
  `enabled` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1启用 0停用',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `create_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人',
  `update_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_tenant_suite_key`(`tenant_id`, `suite_key`) USING BTREE,
  INDEX `idx_tenant_enabled`(`tenant_id`, `enabled`, `deleted`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '评测套件' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for ma_candidate
-- ----------------------------
DROP TABLE IF EXISTS `ma_candidate`;
CREATE TABLE `ma_candidate`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `ma_id` bigint(20) NOT NULL COMMENT 'ma_def.id',
  `target_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'AGENT' COMMENT '候选目标类型：AGENT=子 Agent / MA=另一套编排方案 / WORKFLOW=已发布工作流',
  `agent_id` bigint(20) NULL DEFAULT NULL COMMENT '候选子 agent_def.id；target_type=AGENT 时必填，MA 候选为 NULL',
  `ma_def_id` bigint(20) NULL DEFAULT NULL COMMENT 'target_type=MA 时指向 ma_def.id；AGENT 恒为 NULL',
  `workflow_def_id` bigint(20) NULL DEFAULT NULL COMMENT 'target_type=WORKFLOW 时指向 workflow_def.id；AGENT / MA 恒为 NULL',
  `route_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '方案内唯一的路由键/意图标签',
  `intent_desc` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '意图说明，喂给判路由或作为串行步骤说明',
  `sort_no` int(11) NOT NULL DEFAULT 0 COMMENT '排序，越小越靠前',
  `enabled` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1启用 0停用',
  `is_gate` tinyint(4) NOT NULL DEFAULT 0 COMMENT '1=显式闸门成员（交付后按序上场验收），0=未打标（按名称 / 简介关键词兜底）',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_ma_candidate_ma_route`(`ma_id`, `route_key`) USING BTREE,
  INDEX `idx_ma_candidate_ma_sort`(`ma_id`, `sort_no`) USING BTREE,
  INDEX `idx_ma_candidate_agent`(`agent_id`) USING BTREE,
  INDEX `idx_ma_candidate_ma_target`(`ma_def_id`) USING BTREE,
  INDEX `idx_ma_candidate_workflow_target`(`workflow_def_id`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '多智能体方案候选（MA-P2 刀1）' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for ma_def
-- ----------------------------
DROP TABLE IF EXISTS `ma_def`;
CREATE TABLE `ma_def`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `tenant_id` bigint(20) NOT NULL DEFAULT 1 COMMENT '租户；一期由配置项提供',
  `code` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '方案编码，租户内唯一',
  `name` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '方案名称',
  `description` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '方案说明：被当作路由目标时的意图说明，与 agent_def.description 同语义',
  `avatar_config` json NULL COMMENT '方案形象：preset{icon,color} 或 custom{url}',
  `template` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'ROUTER_PARALLEL' COMMENT '编排模板：ROUTER_PARALLEL/FIXED_SEQUENCE/FIXED_PARALLEL/CRITIC_LOOP/ROUTER_THEN_SEQUENCE',
  `entry_slot` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci GENERATED ALWAYS AS (if((`template` = 'ENTRY_ROUTER'),'ENTRY',NULL)) STORED COMMENT '入口唯一槽：非入口恒为 NULL，配合唯一索引保证每租户仅一条入口' NULL,
  `config_json` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '与 agent_def.runtime_config_json 同构的编排配置',
  `root_agent_id` bigint(20) NULL DEFAULT NULL COMMENT '绑定的 ROUTER；NULL=虚拟根（本刀不可试跑）',
  `enabled` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1启用 0停用；同一 root_agent_id 最多一条启用中',
  `is_reception_default` tinyint(4) NOT NULL DEFAULT 0 COMMENT '1=平台默认接待方案；唯一索引保证每租户仅一条',
  `reception_slot` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci GENERATED ALWAYS AS (if((`is_reception_default` = 1),'DEFAULT',NULL)) STORED COMMENT '默认接待唯一槽：非默认恒为 NULL' NULL,
  `version` int(11) NOT NULL DEFAULT 1 COMMENT '方案版本，每次保存 +1',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人用户ID',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人用户ID',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_ma_def_tenant_code`(`tenant_id`, `code`) USING BTREE,
  UNIQUE INDEX `uk_ma_def_reception`(`tenant_id`, `reception_slot`) USING BTREE,
  UNIQUE INDEX `uk_ma_def_entry_slot`(`tenant_id`, `entry_slot`) USING BTREE,
  INDEX `idx_ma_def_tenant_root`(`tenant_id`, `root_agent_id`) USING BTREE,
  INDEX `idx_ma_def_tenant_enabled`(`tenant_id`, `enabled`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '多智能体方案（MA-P2 刀1）' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for memory_agent_policy
-- ----------------------------
DROP TABLE IF EXISTS `memory_agent_policy`;
CREATE TABLE `memory_agent_policy`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `agent_id` bigint(20) NOT NULL COMMENT 'agent_def.id',
  `enable_short` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1开 0关',
  `enable_long` tinyint(4) NOT NULL DEFAULT 0,
  `max_short_items` int(11) NOT NULL DEFAULT 20,
  `max_long_items` int(11) NOT NULL DEFAULT 100,
  `ctx_max_turns` int(11) NOT NULL DEFAULT 20 COMMENT '上下文滑动窗口最大轮数',
  `ctx_max_chars` int(11) NOT NULL DEFAULT 32000 COMMENT '上下文窗口最大字符',
  `ctx_idle_ttl_sec` int(11) NOT NULL DEFAULT 7200 COMMENT '上下文 Redis idle TTL 秒',
  `short_default_ttl_sec` int(11) NOT NULL DEFAULT 86400 COMMENT 'SHORT 无 expired_time 时默认 TTL 秒',
  `summary_model_instance_id` bigint(20) NULL DEFAULT NULL COMMENT '会话滚动摘要用模型实例；空=平台默认 SUMMARY 用途',
  `enable_long_extract` tinyint(4) NOT NULL DEFAULT 0 COMMENT '1=允许模型批抽长期偏好；平台默认关，显式记住另受 long_extract_on_explicit',
  `long_extract_model_instance_id` bigint(20) NULL DEFAULT NULL COMMENT '长期偏好抽取模型；空=同摘要模型/平台默认',
  `long_extract_on_session_end` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1=会话结束触发抽取',
  `long_extract_on_explicit` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1=用户明确「记住」类意图立即抽取',
  `status` tinyint(4) NOT NULL DEFAULT 1,
  `remark` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  `deleted` tinyint(4) NOT NULL DEFAULT 0,
  `created_by` bigint(20) NULL DEFAULT NULL,
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL,
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_agent_id`(`agent_id`) USING BTREE,
  INDEX `idx_status`(`status`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'Agent 记忆与上下文窗口策略' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for memory_item
-- ----------------------------
DROP TABLE IF EXISTS `memory_item`;
CREATE TABLE `memory_item`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `agent_id` bigint(20) NULL DEFAULT NULL COMMENT 'agent_def.id；可空表示全局策略记忆',
  `user_id` bigint(20) NULL DEFAULT NULL COMMENT '平台用户；控制台场景',
  `app_id` bigint(20) NULL DEFAULT NULL COMMENT '预留应用维度',
  `session_id` bigint(20) NULL DEFAULT NULL COMMENT '短期记忆关联试跑/会话',
  `scope` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT 'SHORT / LONG / AGENT',
  `title` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  `fact_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'LONG 稳定事实键；同 agent+user+scope 合并更新；SHORT/AGENT 可空',
  `content` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '记忆正文；禁密钥',
  `content_hash` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '去重可选',
  `importance` int(11) NOT NULL DEFAULT 0 COMMENT '0-100 可选',
  `status` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1正常 0停用',
  `expired_time` datetime NULL DEFAULT NULL COMMENT '过期时间；SHORT 常用',
  `remark` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  `vector_sync_status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'PENDING' COMMENT '向量同步状态：PENDING 待同步 / SYNCED 无需动作 / FAILED 失败待重试',
  `vector_sync_fail_count` int(11) NOT NULL DEFAULT 0 COMMENT '向量同步失败次数；达到上限后停在 FAILED 只打日志',
  `vector_sync_error` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '最近一次向量同步失败原因（脱敏截断，不含正文与密钥）',
  `deleted` tinyint(4) NOT NULL DEFAULT 0,
  `created_by` bigint(20) NULL DEFAULT NULL,
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL,
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_agent_id`(`agent_id`) USING BTREE,
  INDEX `idx_user_id`(`user_id`) USING BTREE,
  INDEX `idx_session_id`(`session_id`) USING BTREE,
  INDEX `idx_scope`(`scope`) USING BTREE,
  INDEX `idx_status`(`status`) USING BTREE,
  INDEX `idx_expired_time`(`expired_time`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE,
  INDEX `idx_long_fact`(`scope`, `agent_id`, `user_id`, `fact_key`, `deleted`) USING BTREE,
  INDEX `idx_vector_sync`(`scope`, `vector_sync_status`, `vector_sync_fail_count`, `id`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '记忆条目' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for memory_session_extract
-- ----------------------------
DROP TABLE IF EXISTS `memory_session_extract`;
CREATE TABLE `memory_session_extract`  (
  `session_id` bigint(20) NOT NULL COMMENT 'agent_run_session.id',
  `status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT 'DONE / FAILED / SKIPPED（均视为已处理，禁止重试出站）',
  `reason` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '跳过或失败原因码；禁止密钥',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后写入时间',
  PRIMARY KEY (`session_id`) USING BTREE,
  INDEX `idx_status`(`status`) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '会话级 LONG 批抽幂等标记' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for model_credential
-- ----------------------------
DROP TABLE IF EXISTS `model_credential`;
CREATE TABLE `model_credential`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `provider_id` bigint(20) NOT NULL COMMENT 'model_provider.id',
  `name` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '凭证名，如主Key/备用',
  `api_key_cipher` varchar(1024) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT 'AEAD密文，禁止明文',
  `api_key_mask` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '掩码，如 sk-****abcd',
  `status` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1正常 0停用',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人用户ID',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人用户ID',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_provider_id`(`provider_id`) USING BTREE,
  INDEX `idx_status`(`status`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '模型供应商凭证' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for model_instance
-- ----------------------------
DROP TABLE IF EXISTS `model_instance`;
CREATE TABLE `model_instance`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `provider_id` bigint(20) NOT NULL COMMENT 'model_provider.id（冗余便于过滤）',
  `credential_id` bigint(20) NOT NULL COMMENT 'model_credential.id',
  `display_name` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '控制台展示名',
  `model_id` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '厂商模型ID，如 qwen-plus',
  `capability` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT 'CHAT/ROUTER/REWRITE/SUMMARY/MEMORY/EMBEDDING/RERANK/VISION/ASR/TTS/GUARDRAIL',
  `status` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1正常 0停用',
  `platform_locked` tinyint(4) NOT NULL DEFAULT 0 COMMENT '是否平台锁定：1=平台级全局实例（EMBEDDING/RERANK 各最多一条）',
  `extra_json` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '可选扩展JSON：temperature / max_tokens / speechParams（TTS 附加参数）',
  `last_test_time` datetime NULL DEFAULT NULL COMMENT '最后连通测试时间',
  `last_test_ok` tinyint(4) NULL DEFAULT NULL COMMENT '1成功 0失败 空未测',
  `last_test_msg` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '最近测试摘要，禁含Key',
  `embedding_dim` int(11) NULL DEFAULT NULL COMMENT '最近一次连通测试成功快照的向量维度（仅 EMBEDDING 用途写）',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人用户ID',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人用户ID',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  `platform_slot` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci GENERATED ALWAYS AS (if(((`platform_locked` = 1) and (`deleted` = 0)),`capability`,NULL)) STORED COMMENT '平台级唯一槽：EMBEDDING/RERANK 各最多一条（NULL 不参与唯一）' NULL,
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_platform_slot`(`platform_slot`) USING BTREE,
  INDEX `idx_provider_id`(`provider_id`) USING BTREE,
  INDEX `idx_credential_id`(`credential_id`) USING BTREE,
  INDEX `idx_capability`(`capability`) USING BTREE,
  INDEX `idx_status`(`status`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '模型实例' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for model_provider
-- ----------------------------
DROP TABLE IF EXISTS `model_provider`;
CREATE TABLE `model_provider`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `name` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '展示名，如通义千问生产',
  `protocol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT 'OPENAI_COMPAT/DASHSCOPE/ANTHROPIC/CUSTOM',
  `base_url` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT 'API Base URL',
  `status` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1正常 0停用',
  `remark` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '备注',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人用户ID',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人用户ID',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_protocol`(`protocol`) USING BTREE,
  INDEX `idx_status`(`status`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '模型供应商' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for obs_span
-- ----------------------------
DROP TABLE IF EXISTS `obs_span`;
CREATE TABLE `obs_span`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `trace_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT 'obs_trace.trace_id',
  `parent_id` bigint(20) NULL DEFAULT NULL COMMENT '父行 id；根为空；树关联用',
  `step_no` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '展示步骤号 1/2/3.1…；仅并行分叉带点号',
  `seq` int(11) NOT NULL COMMENT '同一 trace 内执行序，从 1 递增',
  `span_type` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT 'ROUTE/AGENT/LLM/TOOL/RETRIEVE/SYSTEM/TASK',
  `name` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '展示名：judge、子Agent名、工具名、模型步骤名等',
  `agent_id` bigint(20) NULL DEFAULT NULL COMMENT '本步所属 Agent',
  `status` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'OK' COMMENT 'RUNNING / OK / ERROR / CANCELLED',
  `start_time` datetime NOT NULL COMMENT '开始时间',
  `end_time` datetime NULL DEFAULT NULL COMMENT '结束时间',
  `latency_ms` int(11) NULL DEFAULT NULL COMMENT '本步耗时毫秒',
  `input_text` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '输入全文；打码；LLM=提示/消息 TOOL=入参',
  `output_text` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '输出全文；打码；LLM=模型返回 TOOL=出参',
  `error_summary` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '本步失败摘要；打码',
  `model_instance_id` bigint(20) NULL DEFAULT NULL COMMENT 'LLM：模型实例 id',
  `model_name` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'LLM：模型名快照',
  `provider` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'LLM：厂商/协议标识',
  `token_prompt` int(11) NULL DEFAULT NULL COMMENT 'LLM：prompt tokens（展示，不计价）',
  `token_completion` int(11) NULL DEFAULT NULL COMMENT 'LLM：completion tokens',
  `token_total` int(11) NULL DEFAULT NULL COMMENT 'LLM：total tokens',
  `finish_reason` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'LLM：stop/tool_calls/length/error 等',
  `billing_ledger_id` bigint(20) NULL DEFAULT NULL COMMENT '可选关联 billing_token_ledger.id；金额仍以计费为准',
  `temperature` decimal(8, 4) NULL DEFAULT NULL COMMENT 'LLM：采样温度快照',
  `max_tokens` int(11) NULL DEFAULT NULL COMMENT 'LLM：请求 max_tokens 快照',
  `tool_id` bigint(20) NULL DEFAULT NULL COMMENT 'TOOL：tool_item.id',
  `tool_name` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'TOOL：调用名快照',
  `tool_type` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'TOOL：BUILTIN/MCP/HTTP 等',
  `tool_call_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'TOOL：协议 call id',
  `retry_count` int(11) NULL DEFAULT 0 COMMENT 'TOOL：重试次数',
  `tool_success` tinyint(4) NULL DEFAULT NULL COMMENT 'TOOL：1成功 0失败',
  `route_decision` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'ROUTE：决策摘要',
  `child_agent_id` bigint(20) NULL DEFAULT NULL COMMENT 'ROUTE：选中子 Agent',
  `retrieve_query` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT 'RETRIEVE：检索 query',
  `retrieve_hit_count` int(11) NULL DEFAULT NULL COMMENT 'RETRIEVE：命中条数',
  `retrieve_top_k` int(11) NULL DEFAULT NULL COMMENT 'RETRIEVE：topK',
  `retrieve_kb_id` bigint(20) NULL DEFAULT NULL COMMENT 'RETRIEVE：知识库 id',
  `attrs_json` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '扩展 JSON 字符串；禁密钥明文',
  `content` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '旧正文兼容列；新埋点可空，以 input/output 为准',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_trace_seq`(`trace_id`, `seq`) USING BTREE,
  INDEX `idx_span_type`(`span_type`) USING BTREE,
  INDEX `idx_agent_id`(`agent_id`) USING BTREE,
  INDEX `idx_model_instance_id`(`model_instance_id`) USING BTREE,
  INDEX `idx_tool_id`(`tool_id`) USING BTREE,
  INDEX `idx_tool_name`(`tool_name`) USING BTREE,
  INDEX `idx_billing_ledger_id`(`billing_ledger_id`) USING BTREE,
  INDEX `idx_parent_id`(`parent_id`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'Trace Span：执行链路一步（含路由树）' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for obs_trace
-- ----------------------------
DROP TABLE IF EXISTS `obs_trace`;
CREATE TABLE `obs_trace`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `trace_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '业务 traceId，全局唯一',
  `session_id` bigint(20) NOT NULL COMMENT 'agent_run_session.id；对话场景必填',
  `agent_id` bigint(20) NULL DEFAULT NULL COMMENT '开跑 Agent；ROUTER 则为路由 Agent',
  `user_id` bigint(20) NOT NULL COMMENT '平台用户；admin 看全部，其它只看自己',
  `app_id` bigint(20) NULL DEFAULT NULL COMMENT '应用 id；试跑可空',
  `channel` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'CONSOLE' COMMENT 'CONSOLE / APP_API',
  `title` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '用户问题全文；打码；中栏展示与模糊搜',
  `workflow_run_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '编排：同一次运行 id；对话可空',
  `task_node_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '编排：节点 id/key；对话可空',
  `root_trace_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '编排：根 trace；对话可空',
  `status` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT 'RUNNING / OK / ERROR / CANCELLED；创建时 RUNNING',
  `start_time` datetime NOT NULL COMMENT '开始时间',
  `end_time` datetime NULL DEFAULT NULL COMMENT '结束时间',
  `latency_ms` int(11) NULL DEFAULT NULL COMMENT '整次耗时毫秒',
  `error_summary` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '整次失败摘要；打码',
  `round_count` int(11) NULL DEFAULT NULL COMMENT 'ReAct 轮数',
  `llm_call_count` int(11) NULL DEFAULT NULL COMMENT '本 trace 内 LLM 步数',
  `tool_call_count` int(11) NULL DEFAULT NULL COMMENT '本 trace 内 TOOL 步数',
  `retrieve_call_count` int(11) NULL DEFAULT NULL COMMENT '本 trace 内 RETRIEVE 步数',
  `token_prompt` int(11) NULL DEFAULT NULL COMMENT '本提问 prompt tokens 汇总（展示，不计价）',
  `token_completion` int(11) NULL DEFAULT NULL COMMENT '本提问 completion tokens 汇总',
  `token_total` int(11) NULL DEFAULT NULL COMMENT '本提问 token 合计',
  `primary_model_instance_id` bigint(20) NULL DEFAULT NULL COMMENT '主模型实例 id',
  `primary_model_name` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '主模型名快照',
  `finish_reason` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'completed/cancelled/timeout/max_rounds/error 等',
  `attrs_json` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '扩展 JSON 字符串；禁密钥明文',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_trace_id`(`trace_id`) USING BTREE,
  INDEX `idx_session_id`(`session_id`) USING BTREE,
  INDEX `idx_user_id`(`user_id`) USING BTREE,
  INDEX `idx_agent_id`(`agent_id`) USING BTREE,
  INDEX `idx_start_time`(`start_time`) USING BTREE,
  INDEX `idx_channel`(`channel`) USING BTREE,
  INDEX `idx_status`(`status`) USING BTREE,
  INDEX `idx_workflow_run_id`(`workflow_run_id`) USING BTREE,
  INDEX `idx_task_node_id`(`task_node_id`) USING BTREE,
  INDEX `idx_root_trace_id`(`root_trace_id`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '调用 Trace：一次用户提问' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for prompt_global_constraint
-- ----------------------------
DROP TABLE IF EXISTS `prompt_global_constraint`;
CREATE TABLE `prompt_global_constraint`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `locale` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'zh-CN' COMMENT '多语言预留；当前统一 zh-CN',
  `content` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '全局红线/语言/脱敏等',
  `version` int(11) NOT NULL DEFAULT 1 COMMENT '版本号',
  `status` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0草稿 1已发布',
  `is_active` tinyint(4) NOT NULL DEFAULT 0 COMMENT '同 locale 下当前生效=1；每 locale 至多一条生效（应用层保证）',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `create_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人',
  `update_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_locale_ver`(`locale`, `version`) USING BTREE,
  INDEX `idx_locale_active`(`locale`, `is_active`, `deleted`) USING BTREE,
  INDEX `idx_status`(`status`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE,
  INDEX `idx_locale_active_status`(`locale`, `is_active`, `status`, `deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '提示词 L1 平台约束' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for prompt_template
-- ----------------------------
DROP TABLE IF EXISTS `prompt_template`;
CREATE TABLE `prompt_template`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `template_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '如 CHAT_DEFAULT、ROUTER_JUDGE、QUERY_REWRITE',
  `name` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '模板中文名',
  `purpose` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT 'CHAT/ROUTER/REWRITE/SUMMARY/MEMORY/...',
  `locale` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'zh-CN' COMMENT '多语言预留；当前统一 zh-CN',
  `protocol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '空=通用；OPENAI_COMPAT/DASHSCOPE/ANTHROPIC 薄补丁',
  `version` int(11) NOT NULL DEFAULT 1 COMMENT '版本号',
  `status` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0草稿 1已发布',
  `is_active` tinyint(4) NOT NULL DEFAULT 0 COMMENT '同 template_key+locale 当前生效=1',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `remark` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '内部备注，永不注入模型',
  `create_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人',
  `update_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_key_locale_ver`(`template_key`, `locale`, `version`) USING BTREE,
  INDEX `idx_purpose`(`purpose`) USING BTREE,
  INDEX `idx_key_active`(`template_key`, `locale`, `is_active`, `deleted`) USING BTREE,
  INDEX `idx_status`(`status`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE,
  INDEX `idx_purpose_active`(`purpose`, `locale`, `is_active`, `status`, `deleted`) USING BTREE,
  INDEX `idx_key_ver_deleted`(`template_key`, `locale`, `version`, `deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '提示词 L2 用途模板' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for prompt_template_segment
-- ----------------------------
DROP TABLE IF EXISTS `prompt_template_segment`;
CREATE TABLE `prompt_template_segment`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `template_id` bigint(20) NOT NULL COMMENT 'prompt_template.id',
  `seg_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT 'role/output_contract/routing_rules/...',
  `display_name` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT 'L3 表单 Label，如「角色设定」',
  `sort_no` int(11) NOT NULL DEFAULT 0 COMMENT '组装与展示顺序，越小越前',
  `mutable` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0=core锁定 1=soft可被L3覆盖',
  `required` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1=缺段组装失败',
  `content` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '段落正文',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_tpl_seg`(`template_id`, `seg_key`) USING BTREE,
  INDEX `idx_template_id`(`template_id`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE,
  INDEX `idx_tpl_sort`(`template_id`, `sort_no`, `deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '提示词 L2 模板段落' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for rag_chunk
-- ----------------------------
DROP TABLE IF EXISTS `rag_chunk`;
CREATE TABLE `rag_chunk`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键；同时作为 Milvus 主键 id',
  `tenant_id` bigint(20) NOT NULL DEFAULT 0 COMMENT '租户',
  `kb_id` bigint(20) NOT NULL COMMENT 'rag_knowledge_base.id',
  `doc_id` bigint(20) NOT NULL COMMENT 'rag_document.id',
  `chunk_index` int(11) NOT NULL COMMENT '文档内切片序号，从 0 起',
  `parent_chunk_id` bigint(20) NULL DEFAULT NULL COMMENT '父块（条目型/超长再切）',
  `part_index` int(11) NULL DEFAULT NULL COMMENT '超长切分序号，从 1 起',
  `strategy` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '切片策略：HIERARCHICAL/ENTRY_BASED/TABULAR/NARRATIVE',
  `section_path` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '章节路径：文章/节标题、条目名或表头',
  `char_start` int(11) NULL DEFAULT NULL COMMENT '在解析文本中的起始偏移（含），0 起；空表示未建立映射',
  `char_end` int(11) NULL DEFAULT NULL COMMENT '在解析文本中的结束偏移（不含）',
  `content` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '切片原文（完整正文以本列为准）',
  `token_est` int(11) NULL DEFAULT NULL COMMENT '估算 token 数',
  `milvus_pk` bigint(20) NULL DEFAULT NULL COMMENT 'Milvus 主键，通常等于 id',
  `version` int(11) NOT NULL DEFAULT 1 COMMENT '重嵌递增',
  `content_hash` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '去重/变更检测',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0正常 1软删；检索强制 deleted=0',
  `effective_from` bigint(20) NOT NULL DEFAULT 0 COMMENT 'epoch 秒，0=立即',
  `expire_time` bigint(20) NOT NULL DEFAULT 0 COMMENT 'epoch 秒，0=永不过期',
  `create_by` bigint(20) NULL DEFAULT NULL COMMENT '上传人用户ID',
  `owner_user_id` bigint(20) NULL DEFAULT NULL COMMENT '可选归属；检索默认不按人过滤',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_kb_doc`(`kb_id`, `doc_id`) USING BTREE,
  INDEX `idx_doc_chunk`(`doc_id`, `chunk_index`) USING BTREE,
  FULLTEXT INDEX `ft_rag_chunk_content`(`content`) WITH PARSER `ngram`
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'RAG 切片表（② 使用）' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for rag_document
-- ----------------------------
DROP TABLE IF EXISTS `rag_document`;
CREATE TABLE `rag_document`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `tenant_id` bigint(20) NOT NULL DEFAULT 0 COMMENT '租户',
  `kb_id` bigint(20) NOT NULL COMMENT 'rag_knowledge_base.id',
  `title` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '标题（通常为文件名）',
  `source_uri` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '原文件路径或对象存储地址',
  `mime` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'MIME 或扩展名',
  `byte_size` bigint(20) NULL DEFAULT NULL COMMENT '原文件字节数',
  `content_hash` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '原文件 SHA-256，用于重灌去重',
  `chunk_count` int(11) NOT NULL DEFAULT 0 COMMENT '切片数',
  `status` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING / RUNNING / READY / FAILED',
  `error_msg` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '失败原因',
  `version` int(11) NOT NULL DEFAULT 1 COMMENT '重灌递增',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '上传人用户ID',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_kb_status`(`kb_id`, `status`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'RAG 文档表（② 使用）' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for rag_document_parse
-- ----------------------------
DROP TABLE IF EXISTS `rag_document_parse`;
CREATE TABLE `rag_document_parse`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `tenant_id` bigint(20) NOT NULL DEFAULT 0 COMMENT '租户',
  `kb_id` bigint(20) NOT NULL COMMENT 'rag_knowledge_base.id',
  `doc_id` bigint(20) NOT NULL COMMENT 'rag_document.id，一篇文档只保留一份当前解析产物',
  `content` longtext CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '本轮入库实际使用的解析文本（已统一 \\n）',
  `char_count` int(11) NOT NULL DEFAULT 0 COMMENT '解析文本字符数',
  `header_count` int(11) NOT NULL DEFAULT 0 COMMENT '结构识别出的标题数；未识别时为 0',
  `doc_type` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'IR 原型：ENTRY_BASED/HIERARCHICAL/NARRATIVE/TABULAR',
  `strategy` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '实际路由到的切片策略',
  `version` int(11) NOT NULL DEFAULT 1 COMMENT '入库轮次，随重灌/重切递增',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_doc_id`(`doc_id`) USING BTREE,
  INDEX `idx_kb_doc`(`kb_id`, `doc_id`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'RAG 文档解析文本产物（对照与重切预览）' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for rag_ingest_task
-- ----------------------------
DROP TABLE IF EXISTS `rag_ingest_task`;
CREATE TABLE `rag_ingest_task`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `tenant_id` bigint(20) NOT NULL DEFAULT 0 COMMENT '租户',
  `kb_id` bigint(20) NOT NULL COMMENT 'rag_knowledge_base.id',
  `doc_id` bigint(20) NOT NULL COMMENT 'rag_document.id',
  `status` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/RUNNING/SUCCESS/FAILED',
  `stage` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '当前阶段：解析/结构识别/切片/向量化/写入',
  `stage_trace` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '五步阶段摘要 JSON：[{stage,status,elapsedMs,summary}]，每轮入库重置',
  `progress` int(11) NOT NULL DEFAULT 0 COMMENT '0-100',
  `attempts` int(11) NOT NULL DEFAULT 0 COMMENT '已尝试次数，重试 +1',
  `error_msg` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '失败原因；成功时清空',
  `start_time` datetime NULL DEFAULT NULL COMMENT '本轮开始时间',
  `finish_time` datetime NULL DEFAULT NULL COMMENT '本轮结束时间',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '触发人用户ID',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_doc`(`doc_id`) USING BTREE,
  INDEX `idx_kb_status`(`kb_id`, `status`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'RAG 异步入库任务' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for rag_kb_grant
-- ----------------------------
DROP TABLE IF EXISTS `rag_kb_grant`;
CREATE TABLE `rag_kb_grant`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `tenant_id` bigint(20) NOT NULL DEFAULT 0 COMMENT '租户',
  `kb_id` bigint(20) NOT NULL COMMENT 'rag_knowledge_base.id',
  `grant_type` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT 'USER / DEPT / ROLE',
  `grant_target_id` bigint(20) NOT NULL COMMENT '被授权对象 id',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人用户ID',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_kb`(`kb_id`) USING BTREE,
  INDEX `idx_target`(`grant_type`, `grant_target_id`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'RAG 知识库授权（二期启用）' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for rag_knowledge_base
-- ----------------------------
DROP TABLE IF EXISTS `rag_knowledge_base`;
CREATE TABLE `rag_knowledge_base`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `tenant_id` bigint(20) NOT NULL DEFAULT 0 COMMENT '租户；一期恒为 0',
  `name` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '知识库名称',
  `description` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '描述',
  `store_type` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT 'LOCAL_MILVUS；DIFY_API/BAILIAN_API 预留',
  `collection_name` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '实际 Collection 名（系统生成）',
  `store_capability` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'DENSE_BM25 / DENSE_ONLY；建集后回填',
  `embedding_model_id` bigint(20) NOT NULL COMMENT 'model_instance.id，用途必须为 EMBEDDING',
  `vector_dimension` int(11) NOT NULL COMMENT '向量维度，建库后锁定',
  `rerank_model_id` bigint(20) NULL DEFAULT NULL COMMENT '可选，model_instance.id，用途 RERANK',
  `isolation_mode` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'PHYSICAL' COMMENT 'PHYSICAL / LOGICAL / PUBLIC',
  `visibility` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'PRIVATE' COMMENT 'PUBLIC / RESTRICTED / PRIVATE',
  `retrieval_config` json NULL COMMENT 'topK、RRF k、改写/Rerank 开关等默认检索参数',
  `ingest_config` json NULL COMMENT 'chunk_size / overlap 等入库参数（② 使用）',
  `status` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'INIT_FAILED' COMMENT 'READY / INIT_FAILED / DISABLED',
  `error_msg` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '初始化失败原因（已完成初始化时清空）',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人用户ID',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人用户ID',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_tenant_name`(`tenant_id`, `name`) USING BTREE,
  INDEX `idx_status`(`status`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'RAG 知识库主表' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for skill_def
-- ----------------------------
DROP TABLE IF EXISTS `skill_def`;
CREATE TABLE `skill_def`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `name` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '调用名/唯一业务键（未删范围内唯一，应用层校验）',
  `title` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '展示标题',
  `description` varchar(1000) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '简介，卡片摘要',
  `trigger_keywords` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '触发关键词，逗号分隔，命中则强制注入 Prompt',
  `content_md` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT 'Skill 正文 Markdown（一期存全文）',
  `version` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT '1' COMMENT '版本号字符串；一期不做多版本表',
  `status` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1正常 0停用',
  `remark` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '备注',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人用户ID',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人用户ID',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_name`(`name`) USING BTREE,
  INDEX `idx_status`(`status`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'Skill 定义（一期单表 skill_def）' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for skill_version
-- ----------------------------
DROP TABLE IF EXISTS `skill_version`;
CREATE TABLE `skill_version`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `skill_id` bigint(20) NOT NULL COMMENT 'skill_def.id',
  `version_no` int(11) NOT NULL COMMENT '版本号，从 1 递增；同 Skill 唯一',
  `content_md` mediumtext CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '该版本 Markdown 正文快照',
  `description` varchar(1000) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '该版本简介；生效时镜像到 skill_def.description',
  `publish_status` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0草稿 1已发布',
  `is_active` tinyint(4) NOT NULL DEFAULT 0 COMMENT '同 Skill 至多一条=1，且必须已发布',
  `published_at` datetime NULL DEFAULT NULL COMMENT '发布时间',
  `published_by` bigint(20) NULL DEFAULT NULL COMMENT '发布人',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  `active_flag` tinyint(4) GENERATED ALWAYS AS (if((`is_active` = 1),1,NULL)) STORED COMMENT '生效位生成列（唯一索引兜底）' NULL,
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_skill_ver`(`skill_id`, `version_no`) USING BTREE,
  UNIQUE INDEX `uk_skill_active`(`skill_id`, `active_flag`) USING BTREE,
  INDEX `idx_skill_status`(`skill_id`, `publish_status`) USING BTREE,
  INDEX `idx_published_at`(`published_at`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'Skill 版本（正文快照，草稿/已发布/唯一生效）' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for sys_app
-- ----------------------------
DROP TABLE IF EXISTS `sys_app`;
CREATE TABLE `sys_app`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `app_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '对外 appId',
  `app_secret_hash` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '密钥哈希，勿存明文',
  `name` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL,
  `dept_id` bigint(20) NULL DEFAULT NULL COMMENT '归属部门，列表隔离用',
  `status` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1启用 0停用',
  `remark` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  `deleted` tinyint(4) NOT NULL DEFAULT 0,
  `created_by` bigint(20) NULL DEFAULT NULL,
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL,
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_app_key`(`app_key`) USING BTREE,
  INDEX `idx_dept`(`dept_id`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '调用方应用' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for sys_app_agent
-- ----------------------------
DROP TABLE IF EXISTS `sys_app_agent`;
CREATE TABLE `sys_app_agent`  (
  `app_id` bigint(20) NOT NULL,
  `agent_id` bigint(20) NOT NULL COMMENT '关联 agent 业务表主键',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (`app_id`, `agent_id`) USING BTREE,
  INDEX `idx_agent`(`agent_id`) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '应用-Agent授权' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for sys_dept
-- ----------------------------
DROP TABLE IF EXISTS `sys_dept`;
CREATE TABLE `sys_dept`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '部门ID',
  `parent_id` bigint(20) NOT NULL DEFAULT 0 COMMENT '父部门ID，0=根',
  `name` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '部门名称',
  `path` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT '' COMMENT '祖先路径，逗号分隔，如 0,1,3，便于查本部门及以下',
  `sort` int(11) NOT NULL DEFAULT 0 COMMENT '显示顺序，越小越靠前',
  `leader_user_id` bigint(20) NULL DEFAULT NULL COMMENT '负责人用户ID，可空',
  `phone` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '联系电话',
  `status` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1正常 0停用',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `created_by` bigint(20) NULL DEFAULT NULL,
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL,
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_parent`(`parent_id`) USING BTREE,
  INDEX `idx_path`(`path`(191)) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '部门' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for sys_login_log
-- ----------------------------
DROP TABLE IF EXISTS `sys_login_log`;
CREATE TABLE `sys_login_log`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `user_id` bigint(20) NULL DEFAULT NULL,
  `username` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  `login_type` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1密码 2SSO 3apiKey',
  `ip` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  `user_agent` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  `success` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1成功 0失败',
  `message` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_user_time`(`user_id`, `create_time`) USING BTREE,
  INDEX `idx_username_time`(`username`, `create_time`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '登录日志' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for sys_menu
-- ----------------------------
DROP TABLE IF EXISTS `sys_menu`;
CREATE TABLE `sys_menu`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `parent_id` bigint(20) NOT NULL DEFAULT 0 COMMENT '父节点，0=根',
  `type` tinyint(4) NOT NULL COMMENT '1目录 2菜单 3按钮 4目录无折叠',
  `name` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '名称',
  `path` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '路由 path',
  `component` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '前端组件',
  `redirect` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '目录重定向',
  `permission` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '权限码，如 agent:create；按钮必填',
  `icon` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  `sort` int(11) NOT NULL DEFAULT 0,
  `visible` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1显示 0隐藏（路由仍可在）',
  `status` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1正常 0停用',
  `open_type` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0内页 1外链',
  `deleted` tinyint(4) NOT NULL DEFAULT 0,
  `created_by` bigint(20) NULL DEFAULT NULL,
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL,
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_parent`(`parent_id`) USING BTREE,
  INDEX `idx_permission`(`permission`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '菜单与权限码' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for sys_oper_log
-- ----------------------------
DROP TABLE IF EXISTS `sys_oper_log`;
CREATE TABLE `sys_oper_log`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `user_id` bigint(20) NULL DEFAULT NULL,
  `username` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  `dept_id` bigint(20) NULL DEFAULT NULL,
  `module` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT '' COMMENT 'user/role/agent/model/tool/app',
  `action` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT 'create/update/delete/grant/enable/disable',
  `target_type` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '资源类型',
  `target_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '资源ID',
  `request_method` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  `request_url` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  `ip` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  `success` tinyint(4) NOT NULL DEFAULT 1,
  `error_msg` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  `detail_json` json NULL COMMENT '变更摘要，禁止存密码/大报文',
  `cost_ms` int(11) NULL DEFAULT NULL,
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_user_time`(`user_id`, `create_time`) USING BTREE,
  INDEX `idx_module_time`(`module`, `create_time`) USING BTREE,
  INDEX `idx_target`(`target_type`, `target_id`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '平台操作日志' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for sys_role
-- ----------------------------
DROP TABLE IF EXISTS `sys_role`;
CREATE TABLE `sys_role`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT,
  `code` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '角色编码，如 admin/developer/viewer',
  `name` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '角色名称',
  `data_scope` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1仅本人 2本部门 3本部门及以下 4全部 5自定义部门',
  `sort` int(11) NOT NULL DEFAULT 0,
  `status` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1正常 0停用',
  `remark` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  `deleted` tinyint(4) NOT NULL DEFAULT 0,
  `created_by` bigint(20) NULL DEFAULT NULL,
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL,
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_code`(`code`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '平台角色' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for sys_role_dept
-- ----------------------------
DROP TABLE IF EXISTS `sys_role_dept`;
CREATE TABLE `sys_role_dept`  (
  `role_id` bigint(20) NOT NULL,
  `dept_id` bigint(20) NOT NULL,
  PRIMARY KEY (`role_id`, `dept_id`) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '角色-自定义部门范围' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for sys_role_menu
-- ----------------------------
DROP TABLE IF EXISTS `sys_role_menu`;
CREATE TABLE `sys_role_menu`  (
  `role_id` bigint(20) NOT NULL,
  `menu_id` bigint(20) NOT NULL,
  PRIMARY KEY (`role_id`, `menu_id`) USING BTREE,
  INDEX `idx_menu`(`menu_id`) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '角色-菜单' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for sys_user
-- ----------------------------
DROP TABLE IF EXISTS `sys_user`;
CREATE TABLE `sys_user`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '用户ID',
  `dept_id` bigint(20) NULL DEFAULT NULL COMMENT '所属部门',
  `username` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '登录名',
  `password_hash` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT 'BCrypt密文',
  `nickname` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '显示名',
  `email` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  `phone` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  `avatar_url` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  `gender` tinyint(4) NULL DEFAULT 0 COMMENT '0未知 1男 2女',
  `status` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1正常 0停用',
  `is_admin` tinyint(4) NOT NULL DEFAULT 0 COMMENT '1超级管理员，跳过部分校验',
  `last_login_time` datetime NULL DEFAULT NULL COMMENT '最近登录时间',
  `last_login_ip` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL,
  `deleted` tinyint(4) NOT NULL DEFAULT 0,
  `created_by` bigint(20) NULL DEFAULT NULL,
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL,
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_username`(`username`) USING BTREE,
  INDEX `idx_dept`(`dept_id`) USING BTREE,
  INDEX `idx_phone`(`phone`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '平台用户' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for sys_user_role
-- ----------------------------
DROP TABLE IF EXISTS `sys_user_role`;
CREATE TABLE `sys_user_role`  (
  `user_id` bigint(20) NOT NULL,
  `role_id` bigint(20) NOT NULL,
  PRIMARY KEY (`user_id`, `role_id`) USING BTREE,
  INDEX `idx_role`(`role_id`) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '用户-角色' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for tool_item
-- ----------------------------
DROP TABLE IF EXISTS `tool_item`;
CREATE TABLE `tool_item`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `source_id` bigint(20) NOT NULL COMMENT 'tool_source.id',
  `name` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '工具名（调用名）',
  `title` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '展示名可选',
  `description` varchar(1000) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '说明',
  `input_schema_json` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT 'JSON schema 原文或摘要',
  `status` tinyint(4) NOT NULL DEFAULT 0 COMMENT '1正常 0停用；MCP 新同步默认 0，BUILTIN 种子可 1',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人用户ID',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人用户ID',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_source_id`(`source_id`) USING BTREE,
  INDEX `idx_status`(`status`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE,
  INDEX `idx_name`(`name`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '工具项' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for tool_source
-- ----------------------------
DROP TABLE IF EXISTS `tool_source`;
CREATE TABLE `tool_source`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `name` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '展示名，如内置工具/某 MCP 源',
  `type` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT 'BUILTIN / MCP',
  `transport` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'MCP 用：一期 SSE；BUILTIN 可空',
  `base_url` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'MCP SSE URL',
  `auth_header_cipher` varchar(1024) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '可选加密 Header/Token（AEAD），同模型 Key 套路',
  `auth_header_mask` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '掩码展示，如 Bearer ****abcd',
  `status` tinyint(4) NOT NULL DEFAULT 1 COMMENT '1正常 0停用（基座语义）',
  `remark` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '备注',
  `last_sync_time` datetime NULL DEFAULT NULL COMMENT '最近同步时间',
  `last_sync_ok` tinyint(4) NULL DEFAULT NULL COMMENT '1成功 0失败',
  `last_sync_msg` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '同步结果摘要；禁止含密钥',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人用户ID',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人用户ID',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_type`(`type`) USING BTREE,
  INDEX `idx_status`(`status`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '工具源' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for workflow_def
-- ----------------------------
DROP TABLE IF EXISTS `workflow_def`;
CREATE TABLE `workflow_def`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `tenant_id` bigint(20) NOT NULL COMMENT '租户',
  `code` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '租户内逻辑编码，创建后冻结',
  `name` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '中文名',
  `description` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '说明',
  `status` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'DRAFT_ONLY' COMMENT 'DRAFT_ONLY / HAS_RELEASE',
  `default_release_id` bigint(20) NULL DEFAULT NULL COMMENT '默认发布指针；空=尚未发布',
  `deleted` tinyint(4) NOT NULL DEFAULT 0 COMMENT '0未删 1已删',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_tenant_code`(`tenant_id`, `code`) USING BTREE,
  INDEX `idx_tenant_status`(`tenant_id`, `status`, `deleted`) USING BTREE,
  INDEX `idx_deleted`(`deleted`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '工作流定义' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for workflow_def_draft
-- ----------------------------
DROP TABLE IF EXISTS `workflow_def_draft`;
CREATE TABLE `workflow_def_draft`  (
  `workflow_id` bigint(20) NOT NULL COMMENT 'workflow_def.id，一对一',
  `graph_json` json NOT NULL COMMENT '草稿图快照：nodes / edges / viewport',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间（乐观锁口径）',
  PRIMARY KEY (`workflow_id`) USING BTREE,
  INDEX `idx_update_time`(`update_time`) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '工作流草稿（1:1 定义）' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for workflow_human_task
-- ----------------------------
DROP TABLE IF EXISTS `workflow_human_task`;
CREATE TABLE `workflow_human_task`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `tenant_id` bigint(20) NOT NULL COMMENT '租户',
  `run_id` bigint(20) NOT NULL COMMENT 'workflow_run.id',
  `node_run_id` bigint(20) NOT NULL COMMENT 'workflow_node_run.id',
  `node_code` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '节点编码，便于展示',
  `status` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'OPEN' COMMENT 'OPEN/DONE/EXPIRED',
  `assignee_rule` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '处理人规则；空=有 human:act 权限即可',
  `timeout_policy` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT 'AUTO_REJECT/AUTO_APPROVE/ESCALATE',
  `form_json` json NULL COMMENT '表单 schema / 上下文快照（本刀简化）',
  `result_json` json NULL COMMENT '决定结果：approved / note / 来源',
  `expire_time` datetime NULL DEFAULT NULL COMMENT '超时时间',
  `decided_by` bigint(20) NULL DEFAULT NULL COMMENT '处理人',
  `decided_time` datetime NULL DEFAULT NULL COMMENT '处理时间',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_human_node_run`(`node_run_id`) USING BTREE,
  INDEX `idx_run_status`(`run_id`, `status`) USING BTREE,
  INDEX `idx_status_expire`(`status`, `expire_time`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '工作流人工待办' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for workflow_node_run
-- ----------------------------
DROP TABLE IF EXISTS `workflow_node_run`;
CREATE TABLE `workflow_node_run`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `run_id` bigint(20) NOT NULL COMMENT 'workflow_run.id',
  `node_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '画布节点 id',
  `node_code` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '节点编码',
  `node_type` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '节点类型码',
  `attempt` int(11) NOT NULL DEFAULT 1 COMMENT '尝试序号；本刀恒为 1',
  `status` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/RUNNING/SUCCESS/FAILED/SKIPPED/WAITING_HUMAN/CANCELLED',
  `input_json` json NULL COMMENT '节点实参',
  `output_json` json NULL COMMENT '节点产出',
  `error_summary` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '失败摘要',
  `reply_text` varchar(2000) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '用户对该节点询问的回复（对话续跑，写入前截断）',
  `selected_edges` varchar(1024) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '本次选中的出边 id，逗号分隔',
  `start_time` datetime NULL DEFAULT NULL COMMENT '开始时间',
  `end_time` datetime NULL DEFAULT NULL COMMENT '结束时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_run_node_attempt`(`run_id`, `node_id`, `attempt`) USING BTREE,
  INDEX `idx_run_status`(`run_id`, `status`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '工作流节点运行态' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for workflow_release
-- ----------------------------
DROP TABLE IF EXISTS `workflow_release`;
CREATE TABLE `workflow_release`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `workflow_id` bigint(20) NOT NULL COMMENT 'workflow_def.id',
  `version` int(11) NOT NULL COMMENT '版本号，从 1 递增',
  `graph_json` json NOT NULL COMMENT '发布时的不可变图快照',
  `fingerprint` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '依赖指纹（SHA-256 十六进制）',
  `publish_note` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '发布说明',
  `published_by` bigint(20) NOT NULL COMMENT '发布人',
  `publish_time` datetime NOT NULL COMMENT '发布时间',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人（等同发布人）',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_wf_ver`(`workflow_id`, `version`) USING BTREE,
  INDEX `idx_workflow_id`(`workflow_id`) USING BTREE,
  INDEX `idx_publish_time`(`publish_time`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '工作流发布版本（不可变）' ROW_FORMAT = Dynamic;

-- ----------------------------
-- Table structure for workflow_run
-- ----------------------------
DROP TABLE IF EXISTS `workflow_run`;
CREATE TABLE `workflow_run`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `tenant_id` bigint(20) NOT NULL COMMENT '租户',
  `workflow_id` bigint(20) NOT NULL COMMENT 'workflow_def.id',
  `release_id` bigint(20) NULL DEFAULT NULL COMMENT 'workflow_release.id；按当前草稿调试时为空（未发布），不伪造发布记录',
  `release_version` int(11) NULL DEFAULT NULL COMMENT '发布版本号；按当前草稿调试时为空（未发布）',
  `draft_base_release_version` int(11) NULL DEFAULT NULL COMMENT '草稿调试开始时的默认发布版本号快照；NULL=当时从未发布（或非草稿调试），之后发布新版也不改写',
  `fingerprint` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '建 run 时图的依赖指纹；草稿调试同样计算，但不对应发布行',
  `trace_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '预留：一 run 一 trace（本刀画布高亮，不写 obs）',
  `status` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'CREATED' COMMENT 'CREATED/RUNNING/PAUSED_HUMAN/SUCCESS/FAILED/CANCELLED',
  `trigger_type` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'TRIAL' COMMENT 'TRIAL/APP/API/MANUAL/WORKBENCH；WORKBENCH=工作台默认接待命中',
  `triggered_by` bigint(20) NULL DEFAULT NULL COMMENT '发起人',
  `app_id` bigint(20) NULL DEFAULT NULL COMMENT 'sys_app.id；应用触发时写入，试跑为空',
  `client_request_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '调用方幂等键；同 app 下唯一',
  `workbench_session_id` bigint(20) NULL DEFAULT NULL COMMENT '工作台会话 agent_run_session.id；试跑 / 应用触发为 NULL',
  `input_json` json NULL COMMENT '试跑输入样例（ctx.input）',
  `output_json` json NULL COMMENT 'END 节点汇总输出',
  `error_summary` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '失败 / 取消中文摘要',
  `graph_json` json NOT NULL COMMENT '建 run 时拷贝的不可变图（发布快照或当时的草稿）',
  `run_limit_ms` bigint(20) NULL DEFAULT NULL COMMENT '整段运行上限（毫秒）；建 run 时按工作流配置∩平台硬顶落库',
  `node_limit_ms` bigint(20) NULL DEFAULT NULL COMMENT '单节点上限（毫秒）；0/NULL=该工作流未配置',
  `run_deadline` datetime NULL DEFAULT NULL COMMENT '整段截止（绝对时刻）；等待时长在恢复时补回，故刷新/回放剩余一致',
  `waiting_since` datetime NULL DEFAULT NULL COMMENT '进入等待（用户回复/人工）的时刻；恢复后清空，等待不计入时限',
  `start_time` datetime NULL DEFAULT NULL COMMENT '进入 RUNNING 的时间',
  `end_time` datetime NULL DEFAULT NULL COMMENT '终态时间',
  `created_by` bigint(20) NULL DEFAULT NULL COMMENT '创建人',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_by` bigint(20) NULL DEFAULT NULL COMMENT '更新人',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_app_request`(`app_id`, `client_request_id`) USING BTREE,
  INDEX `idx_tenant_wf`(`tenant_id`, `workflow_id`, `id`) USING BTREE,
  INDEX `idx_status`(`status`) USING BTREE,
  INDEX `idx_workflow_run_workbench_session`(`workbench_session_id`, `workflow_id`, `status`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '工作流运行实例' ROW_FORMAT = Dynamic;

-- ----------------------------------------------------------------------------
-- 方案（MA）中途停等：子专家发出询问时，整条方案运行挂起并释放线程，
-- 停在哪位成员、问句与选项、已完成成员快照都落在这一行；下一句回复按它续跑。
-- 同一会话只需一条 state=WAITING 的行；历史行保留停等轨迹，不删除。
-- ----------------------------------------------------------------------------
CREATE TABLE `agent_run_ma_wait`  (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `session_id` bigint(20) NOT NULL COMMENT 'agent_run_session.id',
  `ma_def_id` bigint(20) NULL DEFAULT NULL COMMENT 'ma_def.id；旧 Agent 固定串行为空',
  `trace_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '停等时那条调用追踪 traceId；续跑接回同一条链路，不新开',
  `scheme_name` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '方案展示名',
  `template` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'FIXED_SEQUENCE / ROUTER_THEN_SEQUENCE',
  `depth` int(11) NOT NULL DEFAULT 0 COMMENT '嵌套层级；本刀只落 0',
  `parent_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '当前层方案路由键；根层为空',
  `paused_participant_id` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '发出询问的参与者 id',
  `paused_participant_name` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '发出询问的成员展示名',
  `paused_participant_kind` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'agent / workflow / scheme',
  `paused_participant_depth` int(11) NOT NULL DEFAULT 0 COMMENT '参与者嵌套层级',
  `paused_route_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '发出询问成员的路由键',
  `paused_member_json` longtext CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '发出询问成员的完整快照（含 turn）',
  `paused_answer` longtext CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '该成员询问前答出的正文',
  `question` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '问句',
  `options_json` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '等待态选项 JSON（与 CHOICE 事件同形）',
  `reply` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '用户答复的展示文案（审计用）',
  `done_json` longtext CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '已完成成员列表 JSON',
  `remaining_json` longtext CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '待执行成员列表 JSON',
  `skipped_json` longtext CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '已跳过成员列表 JSON',
  `pre_written_keys_json` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '本次停等前已写身份 / 路由的键',
  `seed_done_size` int(11) NOT NULL DEFAULT 0 COMMENT 'done_json 前缀中已完整写过的成员数（再次停等不补写）',
  `written_keys_json` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '本次停等后视为已写的键（续跑去重）',
  `user_text` longtext CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '本轮用户原文',
  `model_user` longtext CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '本轮送给模型的用户侧文本',
  `gateway_json` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '入口参与者身份 JSON（停等补写入口块用）',
  `judge_reasoning` longtext CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '入口判定 / 方案分流推理',
  `decision_block` longtext CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '多意图决策块机器 JSON',
  `ma_plan_id` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '方案本轮计划 id；续跑复用同一张计划卡',
  `ma_plan_version` int(11) NOT NULL DEFAULT 1 COMMENT '方案本轮计划版本',
  `ma_main_correction` tinyint(1) NOT NULL DEFAULT 0 COMMENT '本轮计划的「主及时纠错」生效值；续跑锁定，0＝关闭',
  `main_reworks_json` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '本轮各成员被主及时纠错交回的次数 JSON（与闸门回修分开计数；miss:: 前缀夹带缺结论重试）',
  `gate_reworks_json` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '本轮各闸门已发生的回修轮次 JSON；续跑恢复打回上限',
  `plan_gates_json` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '本轮已锁定的闸门声明 JSON；续跑按快照恢复，不从当前候选重算',
  `state` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'WAITING' COMMENT 'WAITING / DONE / CANCELLED',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_ma_wait_session_state`(`session_id`, `state`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '方案中途停等：子专家询问时的可恢复状态' ROW_FORMAT = Dynamic;

-- -----------------------------------------------------------------------------
-- workspace_file_manifest：线路工作区隔离的会话文件清单
-- 只记相对会话根的逻辑路径与来源运行；不存主机绝对路径、.run 临时目录或密钥。
-- -----------------------------------------------------------------------------
CREATE TABLE `workspace_file_manifest` (
  `id` bigint(20) NOT NULL AUTO_INCREMENT COMMENT '主键',
  `session_key` varchar(96) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '归一化会话键，如 trial-123',
  `session_id` bigint(20) NULL DEFAULT NULL COMMENT 'agent_run_session.id；工作流独立运行可空',
  `logical_path` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '相对会话根的逻辑路径，/ 分隔，不含 .run',
  `content_hash` char(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '内容 SHA-256 十六进制',
  `size_bytes` bigint(20) NOT NULL DEFAULT 0 COMMENT '字节数',
  `source_run_kind` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT 'AGENT / PLAN / WORKFLOW',
  `source_run_code` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT '' COMMENT '方案 / 工作流 / Agent 编码',
  `source_run_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT '' COMMENT '运行稳定标识（不含主机路径）',
  `source_lane` int(11) NOT NULL DEFAULT 0 COMMENT '线路号；0=单路',
  `source_member` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT '' COMMENT '成员路由键；可空',
  `source_wave` varchar(96) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT '' COMMENT '同一轮并发波稳定键；同波冲突、跨波覆盖',
  `version` int(11) NOT NULL DEFAULT 1 COMMENT '同一逻辑路径的版本号，从 1 递增',
  `status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE 当前有效 / CONFLICT 冲突中 / SUPERSEDED 已被替代',
  `storage_path` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '相对会话根的存储位置，禁止写主机绝对路径',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_session_path_version`(`session_key`, `logical_path`, `version`) USING BTREE,
  INDEX `idx_session_status`(`session_key`, `status`, `logical_path`) USING BTREE,
  INDEX `idx_source_run`(`session_key`, `source_run_id`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '会话工作区文件清单（当前有效版本与来源）' ROW_FORMAT = Dynamic;

SET FOREIGN_KEY_CHECKS = 1;
