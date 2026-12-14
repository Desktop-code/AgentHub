# AgentHub

**可独立部署的企业 Agent 中台。** 用配置把模型、工具、知识库、提示词、记忆、技能装成可运行的 Agent，再用统一的「对话」入口和运行、观测把它们用起来。工作流与方案可以在对话里停等并继续，不必另起一轮。

后端为单模块 Spring Boot，前端为 Vue 3 管理台；可以打成单个 jar 运行，也可以用 Docker Compose 拉起一套带依赖的环境。

入口以外的业务方案开跑，由方案主先排本轮计划：开跑先锁定本轮名单、把计划落库，再按成员依赖就绪派工——互不依赖的成员可以同时开跑，同一条线内串行；检查 / 验收角色与打回都在同一份计划里推进，并行还是串行由方案主写进这一轮计划。协作模式只在对话入口保留，用于入口分流。

> 文档版本 v2.8 · 口径日期 2026-12-14

[![License](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
![Java](https://img.shields.io/badge/Java-17-orange.svg)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.2-green.svg)
![Vue](https://img.shields.io/badge/Vue-3-42b883.svg)

![对话（多问题）](docs/architecture/images/02-对话-多问题.png)

## 技术栈

| 层 | 选型 |
|---|---|
| 后端 | JDK 17、Spring Boot 3.2（单模块 Maven）、MyBatis-Plus、Sa-Token |
| Agent 引擎 | AgentScope-Java 2.0.5：ReAct、Plan-Execute 与分发执行 |
| 数据 | MySQL 5.7+（兼容 8.0）、Redis、Milvus 2.5+ |
| 前端 | Vue 3 + Vite + TypeScript + Element Plus + Pinia + Vue Router（工作流画布用 Vue Flow） |
| 交付 | Docker Compose（依赖 + 后端 + Nginx 前端）、单 jar 运行 |

## 界面

控制台主要页面如下。对话是统一入口；从入口进入的业务方案，可以从本轮名单一直看到结束汇总。

### 对话

#### 一个问题

![对话（单问题）](docs/architecture/images/01-对话-单问题.png)

入口判定后按参与者成块展示，检索出处贴结果旁。方案轮里成员各自署名；相邻成员之间只有方案主一句交接——关着「主及时纠错」是机械短句，开着是判定短句（模型有返回时附判定思考）。成员收口后结论句常驻，「展开全文」只看正文，右上角执行明细只列当前在跑的步骤，完成后约 2 秒离开。

#### 本轮计划

![本轮计划](docs/architecture/images/16-对话-本轮计划.png)

从入口进入业务方案后，方案头下展示本轮名单，询问与短交接按依赖就绪推进；真两路时计划卡与中栏按线路分块，单线仍收在主轴。对话按发生顺序排列：主、子交替，方案主的句子和交接留在发生的位置；同一成员再次上场另起一张卡，中间检查单独成卡，询问答过不重复询问，补人确认后的机械交接不留。

#### 成员交付与检查

![成员交付与检查](docs/architecture/images/17-对话-成员交付与检查.png)

成员交付的产物挂在成员卡上；检查不通过则交回已上场成员修复。

#### 修复与复检

![修复与复检](docs/architecture/images/18-对话-修复与复检.png)

修复完成后交回复检，复检给出「通过：」。

#### 方案结束汇总

![方案结束汇总](docs/architecture/images/19-对话-方案结束汇总.png)

方案正常收口后由平台按名单组装，不额外调模型；卡内列出已有结论与检查句（真两路时按「线路 1」「线路 2」分组、组内按该路依赖顺序，单线按名单顺序；本图为玩法设计、游戏实现、游戏体验检查「通过：」），下方列出同一批产物，可下载。

### 配置与观测

#### 多智能体

![多智能体](docs/architecture/images/13-多智能体MA.png)

入口只做判定与分发，从入口进入方案时对话里保留一句「交给某方案」的入口段；入口以外的业务方案开跑一律由方案主排本轮计划，方案头下展示名单进度，成员按依赖就绪上场（互不依赖的可并行开跑），检查与打回在原计划里推进。方案新建与编辑是右侧悬浮框，四个页签仍是基础信息、模型配置、路由池、运行配置；运行配置按编排参数、意图、方案主、运行时限分组，只影响展示。方案主一组里是三个方案级开关：主及时纠错、动态加人、模型综述，都默认关；运行时限里可填「整次超时」，留空跟平台默认。

#### 工作流

![工作流](docs/architecture/images/12-工作流-WF.png)

可视化画布，草稿与不可变发布版本分开；支持显式循环节点；画布「调试」按当前草稿运行并跟随执行节点；运行有整段与单节点上限，执行卡可停等后继续。开始节点与 Agent 可声明入参，子图节点绑定已发布工作流、按钉死版本出槽并真正执行，子图文件产物在父图可见可下载；调试框与工作台运行入口仍是一个问题输入，生产入口与按入参声明提供的多字段调用尚未做。

#### Agent 管理

![Agent 管理](docs/architecture/images/10-AGENT管理-网格窗.png)

只放单兵，ReAct 与 Plan-Execute 两种执行方式。

#### 模型管理

![模型管理](docs/architecture/images/03-模型管理-网格栏.png)

供应商 → 凭证 → 实例，按用途建实例并绑定。

#### 工具管理

![工具管理](docs/architecture/images/06-工具-明细.png)

内置工具与 MCP 工具源同页管理；工作区命令只在当前会话容器内执行，目录隔离时直接拒绝。

#### 知识库

![知识库](docs/architecture/images/20-知识库-文档切片.png)

文档入库后可查看解析文本与切片，供后续 Agent 绑定检索。

#### 提示词模板库

![提示词模板库](docs/architecture/images/21-提示词-段落查看.png)

平台全局约束与用途模板分段管理，锁定 Core 不可改，开放 Soft 允许覆盖。

#### Skill 管理

![Skill 管理](docs/architecture/images/22-skill-明细.png)

维护可复用的 Skill 正文，供后续 Agent 绑定使用。

#### 链路追踪

![链路追踪](docs/architecture/images/14-链路追踪-列表.png)

一次提问一条追踪，判定、分发、子专家、工具与模型调用各占一个 span。

## 快速开始

本机 / 单机推荐 **Docker Compose 一键**拉起 MySQL、Redis、Milvus 链路、后端与前端。需要本机已安装 Docker（含 Compose 插件）。

### 1. 克隆并配置 `.env`

```bash
git clone https://github.com/Desktop-code/AgentHub.git
cd AgentHub
cp .env.example .env
```

具体填写步骤见 **`.env.example` 顶部注释**（库口令、主密钥、重置口令、MinIO 等）。不要把真实 `.env` 提交进仓库。

### 2. 启动

按 `.env.example` 配好 `.env` 后执行：

```bash
docker compose up -d --build
```

### 3. 访问

- 地址：`https://localhost:8443`（自签证书需浏览器信任一次）
- 账号：`admin`（口令见 `.env.example` 对 `AGENTHUB_RESET_PASSWORD` 的说明）

空的 `mysql_data` 卷首次启动会按顺序自动导入 `sql/agenthub.sql` → `sql/data-init.sql` → `sql/data-init-agent.sql`。已有卷不会重跑入口脚本；若旧卷缺第三份，对已运行的库单独执行 `sql/data-init-agent.sql`，不要 `docker compose down -v`。

不必先准备 `secrets/application-local.yml` 或证书目录。

### 备选：本机 jar + 前端开发服务

需要本机 JDK 17、Maven 3.8+、Node.js 20+。可用 Compose 只起依赖：`docker compose up -d mysql redis`（知识库再加 `etcd minio milvus`），再按 `.env.example` 与 `application-local.yml.example` 配好本机参数后：

```bash
cd AgentHub-server && mvn -DskipTests package && java -jar target/agenthub-server.jar
cd AgentHub-web && npm install && npm run dev
```

控制台 `http://localhost:5173`，后端默认 `8080`。本机直跑时新库需自行按顺序导入上述三份 SQL。

## 文档

- [架构设计](docs/architecture/AgentHub-架构设计.md)：分层、信息架构、运行时主链路、入口分流与本轮计划和工作流的分工、各能力域边界、部署拓扑、已落地对照与接下来预期。
- [功能说明](docs/architecture/AgentHub-功能说明.md)：各模块行为说明、仓库结构、运行与配置细节。
- [评测软评分服务](scripts/openjudge-sidecar/README.md)：契约、启动与排障。

## 开源协议与致谢

本项目以 **MIT** 许可发布，Copyright (c) 2026 Desktop-code / AgentHub，完整条款见 [LICENSE](LICENSE)。

第三方依赖的许可证与版权声明见 [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md)、[AgentHub-web/THIRD-PARTY-NOTICES.md](AgentHub-web/THIRD-PARTY-NOTICES.md) 与 `LICENSES/` 目录。

工作流画布依赖 Vue Flow（MIT，Copyright (c) 2019-2025 webkid GmbH、Copyright (c) 2021-2025 Burak Cakmakoglu）。本项目只通过公开 API 引用其发行版，未复制或修改其内部源码；再分发时必须保留 `LICENSES/` 下的许可证正文。
