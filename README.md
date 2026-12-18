# LexGuard AI · 智慧笔录法制辅助平台

> **开源声明**：本项目为个人独立从零实现的开源学习与架构演练工程（Spring AI + MCP + 法律垂直 RAG + 四微服务架构），全部采用公开法规文本与虚构测试数据，不包含任何商业或公司源码及真实敏感数据。

基于 **Vue 3 + Vite 6（独立前后端分离）** 与 **Java 21 + Spring Boot 3.5 + Spring AI 1.1 + Spring Cloud Alibaba 2025.0（Nacos）+ Redisson 3.52 + Elasticsearch 8.17(IK) + Neo4j 5.26** 落地的法制审讯智能辅助系统。

## 一、前后端分离 + 四微服务标准架构（单向无环 · 存储与模型严格隔离）

| 模块 | 技术栈 / 端口 | 职责边界 | AI / 存储归属 |
| :--- | :--- | :--- | :--- |
| `lexguard-web` | **Vue 3 + Vite 6** (`5173`) | **独立前端工程（5 个 SFC 视图组件）**：常驻可编辑 + CSS Grid 镜像高亮审讯工作台（支持「采纳并替换」静默落盘、矛盾 A/B 双侧高亮、完整 8 章报告、顶部一键重置演示数据）、交错块流 Markdown 问答、法规切片向量浏览器与 Neo4j 图谱；开发态经 `vite.config.js` 按域代理至 `8081/8083/8084`（生产附 `nginx.conf.example`） | 纯前端工程，与后端完全物理分离 |
| `lexguard-common` | Maven JAR | **纯跨服务契约**：`ApiResponse`、`BizException`、JWT/ABAC `PolicePrincipal`、跨服务 DTO、`InquestSavedEvent` 领域事件、HTML/脱敏/归一化/向量数学工具、`NacosPromptManager`（零 MyBatis、零 Entity） | 无 |
| `lexguard-biz-server` | Spring Boot (`8083`) | **公安基础业务中台**：登录鉴权与全链路统一实时 ABAC 校验中心、案件/人员/办案区、笔录权威读写（短事务落盘 MySQL → 本地投影 ES 双子字段 `plain_text.cjk` → `InquestEventPublisher` SPI 投递 Redis Streams 异步驱动分析，支持 `triggerType=0` 静默落盘）、Neo4j 三层实体对齐图谱、错别字/要素词典（RTopic 实时广播）、打印审计落库、演示环境一键重置 | **0 AI 依赖**；独占 MySQL 业务 6 表 + ES `lg_note_qa` + Neo4j |
| `lexguard-rag-server` | Spring Boot (`8084`) | **法律知识库与检索微服务**：全异步双隔离线程池解析（三级漏斗：DOCX 原生表/嵌图 + PDF 跨页动态去页眉页脚/预检 + 可插拔 VLM/Sidecar + Jsoup 跨页表展平）、`AUTO` 智能文档路由（首中尾采样+结构指纹）、多策略父子切片、`DRAFT` 在线 CRUD、增量 Diff 零空窗发布/删除、Self-Query + BM25+kNN+RRF+Rerank 混合精排、3 级防幻觉 `law_id` 反查校验、统一文本向量化 | **全平台独占** `text-embedding-v4` / `qwen3-rerank` / `Query Rewrite` / `qwen-vl-plus`；独占 MySQL 法规 2 表 + ES `lg_law_parent`/`lg_law_child` |
| `lexguard-mcp-server` | Spring Boot (`8082`) | **纯薄层 MCP 协议网关**：暴露 `STREAMABLE_HTTP` `/mcp` 端点 + `JwtPoliceAuthFilter` + **5 个纯薄 `@Tool` 转发器**（Entity Resolution `searchCases` + 详情工具 `searchCaseNotes` / `queryPersonGraph` / `queryPersonZoneStatus` / `searchActiveLaws`，透传 JWT、审计、超时、裁剪） | **0 DB / 0 ES / 0 Neo4j / 0 Redis / 0 AI 大模型依赖** |
| `lexguard-ai-server` | Spring Boot (`8081`) | **AI 审讯编排与问答中台（纯后端 API/SSE）**：Redis Streams 消费者组（竞争消费 + 手动 `XACK` + 180s PEL `XAUTOCLAIM`）+ 常驻笔录 SSE 频道 + 4 层审讯 DAG（L0 AC 自动机、OCC 乐观并发对账、上下文锚点指纹、矛盾 A/B 双侧定位、三级证据重定位、离线 Eval）+ `BlockAssembler` 交错块流 Agent 问答（100% 走 MCP、`userId:sessionId` 跨角色记忆隔离、会话级法条溯源校验）+ Redisson 三池配额与 Lua 防抖合并槽 | **仅 Chat LLM**（`qwen-flash` / `qwen4-35b-a3b`）；独占 `lg_eval_sample` + ES 分析结果 + Redis |

## 二、快速启动（含 Docker MySQL 与 2 核 4G 服务器部署）

1. **配置根目录 `.env`**（参考 `.env.example`）：填写 `DASHSCOPE_API_KEY`、`DASHSCOPE_BASE_URL`、`DASHSCOPE_API_BASE`、`MYSQL_USER`、`MYSQL_PASS`。
   - MySQL 8.0 已编排进 `docker/docker-compose.yml`（默认映射 `3307:3306` 防与 Windows 本机 3306 冲突，首次启动自动执行 `sql/init_schema.sql`；如需直连 Docker MySQL 请在 `.env` 将 `MYSQL_PORT` 改为 `3307` 或停本机 MySQL 后均设为 `3306`）。
   - **2 核 4G 云服务器部署**：全部 5 中间件 + 4 微服务已完成低内存压缩，详见 `docs/2核4G服务器部署指南.md` 与 `scripts/start-linux-2c4g.sh`。
2. **方式一（命令行一键拉起本地中间件 + 4 后端微服务 + Vue 3 独立前端）**：
   ```powershell
   .\scripts\start-all.ps1                # 默认智能复用本机 MySQL 3306，仅拉起 Redis/ES/Neo4j/Nacos
   .\scripts\start-all.ps1 -Rebuild       # 改完代码重新编译并启动
   .\scripts\stop-all.ps1                 # 停止全部本地前后端服务
   ```
3. **方式二（IDEA 断点调试后端 + 终端启前端，日常开发推荐）**：
   - 先一键拉起本地 Docker 中间件并同步 Nacos 配置：
     ```powershell
     .\scripts\start-all.ps1 -InfraOnly
     ```
   - 再在 IDEA 按序启动/Debug：`LexGuardBizServerApplication` (`8083`) & `LexGuardRagServerApplication` (`8084`) → `LexGuardMcpServerApplication` (`8082`) → `LexGuardAiServerApplication` (`8081`)；
   - 前端单独启动：
     ```powershell
     cd lexguard-web
     npm run dev
     ```
4. **一键更新 / 全量镜像同步 / 空白服务器从零建站（免密 SSH，基于本机 `~/.ssh/id_ed25519`）**：
   ```powershell
   # 日常快速发版（仅同步代码/前端/Nacos配置，不动线上数据库与ES）
   .\scripts\deploy-to-server.ps1                          # 后端4服务 + 前端 + Nacos配置
   .\scripts\deploy-to-server.ps1 -FrontendOnly            # 仅更新前端 Vue 3（~10秒，零后端停机）
   .\scripts\deploy-to-server.ps1 -BackendOnly -Modules ai # 仅编译并重启单个微服务（biz/rag/mcp/ai）
   .\scripts\deploy-to-server.ps1 -ConfigOnly              # 仅热推送 docs/nacos/*.yaml（~2秒，零重启）

   # 本机 1:1 全量镜像覆写到现有线上服务器（代码 + 前端 + Nacos实时配置 + MySQL + ES含1024维向量 + Neo4j + 清Redis）
   .\scripts\deploy-to-server.ps1 -SyncData                # 全量代码 + 全量数据镜像覆写
   .\scripts\deploy-to-server.ps1 -DataOnly                # 仅镜像覆写数据 + Nacos实时配置并重启4服务

   # 全新空白 Linux 服务器一键从零安装全部环境 + 5大中间件 + 全量本机镜像同步上线
   .\scripts\bootstrap-fresh-server.ps1 -ServerHost <新服务器IP>
   .\scripts\bootstrap-fresh-server.ps1 -ServerHost <新服务器IP> -Domain www.your-domain.com
   ```
5. **打开工作台**：本地开发 [http://127.0.0.1:5173](http://127.0.0.1:5173) ｜ 生产部署 `http://<你的服务器IP或域名>`

## 三、核心功能体验路径

1. **常驻编辑 + 事件驱动 4 层审讯分析 & 原文双侧高亮（Tab 1）**：选择 `INQ_9001` 点击「结束审讯并保存」，体验业务中台权威落盘 → Redis Streams 异步消费 → 常驻 SSE 频道连续推送：L0 `<10ms` 秒出「赌咨/诚东派出所」并支持**即时点「采纳并替换」静默落盘且 L1 完成时经 OCC 对账绝不回弹** + L1 触发「询问→讯问」语境规则 + L2 开思考检出 3万/5万 赌资矛盾并**在左侧正文同时高亮供述 A/B 双侧** + L2-B 调法律检索服务反查通过权威《治安管理处罚法》第八十二条 + L3 完整 8 章分析报告 + Trace 面板查看真实 `cached_tokens` 命中率与 `reasoning_content`；演示完毕可点顶部红色「重置演示数据」一键恢复种子态。
2. **交错块流 Agent 问答 + 纯薄层 MCP 网关 + 统一 ABAC 越权拦截（Tab 2）**：切 `P10086 城东民警` 问 `C002 城西盗窃案`（经 `searchCases` 实体定位与业务中台实时 ABAC 精准拦截，且跨角色切换自动按 `userId:sessionId` 隔离多轮记忆）；切 `P90001 市局审核员` 重问同一句（自动两跳查详情且身份证脱敏）；问库内未收录条号可验证 Self-Query 短路与 Closed-Book 零幻觉拒答。
3. **独立法律知识库微服务与增量 Diff 切换（Tab 3）**：全异步上传法规 Word/PDF/TXT（双隔离线程池解析落 `DRAFT`），查看父子切片与 1024 维向量明细、在线修补草稿条文、增量 Diff 发布并在检索实验室体验 `ARTICLE_LOOKUP / FACT_SEARCH` 全链路混合精排 Trace。
4. **Neo4j 三层实体对齐图谱 + 实时 ABAC（Tab 4）**：对比 `C001` 与 `C002` 同名「张伟」的案间隔离与 `C001` 中 `李明 ↔ 李铭` 的 `SUSPECT_SAME` 疑似同人边；用 `P10086` 切选 `C002` 可直观验证图谱接口同样执行实时 ABAC 拦截。
5. **Nacos 实时热扩缩配额 & 12 套 Prompt 热更新**：配置文件统一存放在 `docs/nacos/`，打开 `http://127.0.0.1:8848/nacos`（命名空间 `lexguard`）在线修改并即时生效。
6. **红线词表毫秒级热加载 & 离线 Eval（Tab 5）**：在线新增 `STRICT` 词条经 Redisson `RTopic` 毫秒级触发 AI 编排服务重建 AC 自动机，并一键运行黄金评测集回归门禁查看逐样本对比明细。

## 四、IDEA 全链路 Debug 断点路线图（跨服务生产/消费快速定位）

> 事件驱动解耦后 IDEA 无法直接 Ctrl+Click 跨微服务跳转；已在 [LexGuardConstants.java](lexguard-common/src/main/java/com/lexguard/common/model/LexGuardConstants.java) 与下列全部生产/消费入口处写明双向导航注释，可直接按路线打断点：

1. **路线 1 · 点击「保存笔录 / 保存并全量分析 / 结束审讯并保存」（事件驱动主链路，最核心）**
   - **生产端（`lexguard-biz-server`）**：
     - `InquestController#saveInquest`（`PUT /api/inquest/{id}`）
     - → `InquestBizService#saveInquestNote`（实时 ABAC → 短事务写 MySQL → 本地 ES 投影 → `triggerType >= 1` 发事件）
     - → `RedisStreamInquestEventPublisher#publishInquestSaved`（写入 Redis Stream `lg:stream:inquest:saved`）
   - **消费端（`lexguard-ai-server`）**：
     - `InquestSavedEventConsumer#pollLoop` / `readGroupSafely` / `dispatchMessage`（后台线程 `XREADGROUP BLOCK 2000` 阻塞拉取并反序列化，规避 Redisson 3.52 阻塞保护强转缺陷）
     - → `FourLayerOrchestrator#handleInquestSavedEvent`（投进 `pipelineExecutor` + 锁/防抖槽/GPU 配额，正常完成或合入防抖槽后回调 `XACK`，GPU 429 限流不 ACK 留 PEL 自动补跑）
     - → `FourLayerOrchestrator#executePipelineInternal`（阶段 0 拉正文 → L0 AC → L1 三路扇出 → OCC 复读对账 → L2 矛盾 `L2DeepReasoningService#runL2Conflict` & 量裁+法条反查 `runL2Sentencing` → L3 追问与 8 章报告）
2. **路线 2 · 点击「仅重新分析」（不走 MQ，HTTP 直触）**
   - `NoteAnalyzeController#trigger`（`POST /api/analyze/trigger`）→ `FourLayerOrchestrator#triggerAsync` → `executePipelineInternal`
3. **路线 3 · Tab 2 流式智能问答 Agent（不走 MQ，SSE + MCP）**
   - `SmartQaController#stream`（`POST /api/qa/stream`）→ `SmartQaService#streamAnswer` → `runAgentStep`（多跳并发调 5 个 MCP 工具）

> **IDEA 多线程 Debug 技巧**：`FourLayerOrchestrator` 与 `L2DeepReasoningService` 内部均跑在 `CompletableFuture` 工作线程池中，打断点后务必右键将 **Suspend** 改为 **`Thread`**（不要选 `All`），防止停在某条推理分支时顺手冻住 SSE 心跳与推送线程。
