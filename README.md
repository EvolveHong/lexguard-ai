# LexGuard AI · 智慧笔录法制辅助平台

基于 **Java 21 + Spring Boot 3.5 + Spring AI 1.1 + Spring Cloud Alibaba 2025.0（Nacos）+ Redisson 3.52 + Elasticsearch 8.17(IK) + Neo4j 5.26 + Vue 3** 落地的公安法制审讯智能辅助系统。

## 一、四服务标准微服务架构（单向无环 · 存储与模型严格隔离）

| 模块 | 端口 | 职责边界 | AI / 存储归属 |
| :--- | :--- | :--- | :--- |
| `lexguard-common` | JAR | **纯跨服务契约**：`ApiResponse`、`BizException`、JWT/ABAC `PolicePrincipal`、跨服务 DTO、HTML/脱敏/归一化工具、`NacosPromptManager`（零 MyBatis、零 Entity） | 无 |
| `lexguard-biz-server` | `8083` | **公安基础业务中台**：登录鉴权与统一 ABAC 校验中心、案件/人员/办案区、笔录读写与 ES 投影检索、Neo4j 三层实体对齐图谱、错别字/要素词典、打印审计落库 | **0 AI 依赖**；独占 MySQL 业务 6 表 + ES `lg_note_qa` + Neo4j |
| `lexguard-rag-server` | `8084` | **法律知识库与检索微服务**：`.docx/.pdf/.txt` 解析、4 步父子切片（严分款/项）、`DRAFT` 在线 CRUD、增量 Diff 零空窗发布/删除、BM25+kNN+RRF+Rerank 混合精排、`law_id` 核验、统一文本向量化 | **全平台独占** `text-embedding-v4` / `qwen3-rerank` / `Query Rewrite`；独占 MySQL 法规 2 表 + ES `lg_law_child` |
| `lexguard-mcp-server` | `8082` | **纯薄层 MCP 协议网关**：暴露 `STREAMABLE_HTTP` `/mcp` 端点 + `JwtPoliceAuthFilter` + 4 个纯薄 `@Tool` 转发器（透传 JWT、审计、超时、裁剪） | **0 DB / 0 ES / 0 Neo4j / 0 Redis / 0 AI 大模型依赖** |
| `lexguard-ai-server` | `8081` | **AI 审讯编排与问答中台（托管 Vue 3 前端）**：L0 AC 自动机、4 层审讯 DAG、Prefix Caching、三级证据重定位、流式问答 `StreamAdvisor` + MCP Client、Redisson 三池配额与 Lua 防抖合并槽、离线 Eval | **仅 Chat LLM**（`qwen-flash` / `qwen4-35b-a3b`）；独占 `lg_eval_sample` + ES 分析结果 + Redis |

> **前端访问**：打开 [http://127.0.0.1:8081](http://127.0.0.1:8081)，前端按领域直接调用对应微服务（分析/问答/评测 → `8081`；登录/案件/词典/图谱 → `8083`；法律知识库 RAG → `8084`），生产环境由 Nginx/Gateway 统一反向代理。

## 二、快速启动（重构落地后生效）

1. **确保本机 MySQL（3306）已执行 `sql/init_schema.sql`**，且根目录 `.env` 已配置 `DASHSCOPE_API_KEY`、`DASHSCOPE_BASE_URL`、`DASHSCOPE_API_BASE`、`MYSQL_USER`、`MYSQL_PASS`。
2. **方式一（命令行一键按序拉起 4 个服务）**：
   ```powershell
   .\scripts\start-all.ps1
   ```
   停止全部服务：
   ```powershell
   .\scripts\stop-all.ps1
   ```
3. **方式二（IntelliJ IDEA 启动顺序）**：
   - 先启 `LexGuardBizServerApplication` (`8083`) 与 `LexGuardRagServerApplication` (`8084`)；
   - 再启 `LexGuardMcpServerApplication` (`8082`)；
   - 最后启 `LexGuardAiServerApplication` (`8081`)。
4. **打开 Vue 3 工作台**：访问 [http://127.0.0.1:8081](http://127.0.0.1:8081)

## 三、推荐实战演练路径

1. **4 层审讯分析 & Prefix Caching & 原文高亮（Tab 1 → `8081` 编排 + 调 `8083`/`8084`）**：选择 `INQ_9001` 点击「审讯结束」，观察 L0 `<10ms` 检出「赌咨/诚东派出所」+ L1 触发「询问→讯问」语境规则 + L2 开思考检出 3万/5万 赌资矛盾 + L2-B 调 `8084` 反查权威赌博法条 + Trace 面板查看真实 `cached_tokens` 命中率与 `reasoning_content`。
2. **纯薄层 MCP 网关 + `8083` 统一 ABAC 越权拦截（Tab 2 → `8081 → 8082 → 8083/8084`）**：切 `P10086 城东民警` 问 `C002 城西盗窃案`（被 `8083` ABAC 精准拦截）；再切 `P90001 市局审核员` 重问同一句（放行且身份证自动脱敏）。
3. **独立法律知识库微服务与增量 Diff 切换（Tab 3 → 前端直连 `8084`）**：上传法规 Word/PDF/TXT，查看父子切片与 1024 维向量明细、在线修补草稿条文、增量 Diff 发布并体验全链路混合精排 Trace。
4. **Neo4j 三层实体对齐图谱（Tab 4 → 前端直连 `8083`）**：对比 `C001` 与 `C002` 同名「张伟」的案间隔离，以及 `C001` 中 `李明 ↔ 李铭` 的 `SUSPECT_SAME` 疑似同人边。
5. **Nacos 实时热扩缩配额 & 10 套 Prompt 热更新**：配置文件统一存放在 `docs/nacos/`，打开 `http://127.0.0.1:8848/nacos`（命名空间 `lexguard`）在线修改并即时生效。
6. **红线词表热加载 & 离线 Eval（Tab 5 → 词典直连 `8083`、Eval 走 `8081` + `8084` 向量打分）**：在线新增 `STRICT` 词条触发 `8081` 热重载，并一键运行黄金评测集回归门禁。
