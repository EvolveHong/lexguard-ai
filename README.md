# LexGuard AI · 智慧笔录法制辅助平台

基于 **Java 21 + Spring Boot 3.5 + Spring AI 1.1 + Spring Cloud Alibaba 2025.0（Nacos）+ Redisson 3.52 + Elasticsearch 8.17(IK) + Neo4j 5.26 + Vue 3** 落地的公安法制审讯智能辅助系统。

## 一、模块架构（零循环依赖 4 模块）

| 模块 | 端口 | 职责 |
| :--- | :--- | :--- |
| `lexguard-common` | JAR | 统一响应、JWT / ABAC `PolicePrincipal`、Jsoup 权威富文本清洗、带下标映射归一化/拼音/编辑距离、脱敏与哈希、全平台 `NacosPromptManager`（10 套 Prompt 热更新 + `default-prompts.yaml` 离线兜底） |
| `lexguard-rag-core` | JAR | 共享法律 RAG 核心（8081 与 8082 共用，零循环 HTTP）：`.docx/.pdf/.txt` 解析、4 步父子切片（严分款/项）、增量 Diff 零空窗版本切换、Spring AI `EmbeddingModel`/`ChatClient` 混合精排、`law_id` 反查校验 |
| `lexguard-mcp-server` | `8082` | 独立 Spring AI 1.1 Streamable HTTP `/mcp` Server + `JwtPoliceAuthFilter` + 4 个强制 ABAC 下推 `@Tool` |
| `lexguard-server` | `8081` | 主 AI 编排与 Vue 3 学习工作台：4 层审讯 DAG、L0 AC 自动机热加载、Redisson 三池配额与 Lua 防抖合并槽、Prefix Caching、三级重定位、流式问答 `StreamAdvisor` + MCP 跨线程 JWT 透传、Neo4j 三层实体对齐图谱、打印强拦截与离线 Eval |

## 二、快速启动

1. **确保本机 MySQL（3306）已执行 `sql/init_schema.sql`**，且根目录 `.env` 已配置 `DASHSCOPE_API_KEY`、`DASHSCOPE_BASE_URL`、`DASHSCOPE_API_BASE`、`MYSQL_PASS`。
2. **方式一（命令行一键拉起全套环境与双服务）**：
   ```powershell
   .\scripts\start-all.ps1
   ```
   停止双服务：
   ```powershell
   .\scripts\stop-all.ps1
   ```
3. **方式二（IntelliJ IDEA 直接点 ▶ 启动）**：
   - 先启动 `LexGuardMcpServerApplication`（8082），再启动 `LexGuardServerApplication`（8081）；
   - 通过 Spring Boot 3 原生 `spring.config.import` 自动加载 `.env` 与 Nacos `lexguard` 命名空间配置，免配 Run Configuration。
4. **打开 Vue 3 工作台**：访问 [http://127.0.0.1:8081](http://127.0.0.1:8081)

## 三、推荐实战演练路径

1. **4 层审讯分析 & Prefix Caching & 原文高亮（Tab 1）**：选择 `INQ_9001` 点击「审讯结束」，观察 L0 `<10ms` 检出「赌咨/诚东派出所」+ L1 触发「询问→讯问」语境规则 + L2 开思考检出 3万/5万 赌资矛盾 + L2-B 量裁反查权威赌博法条（演示节选为 `ART70`，完整 2026 新版为 `ART82`）+ Trace 面板查看真实 `cached_tokens` 命中率与 `reasoning_content`。点击「打印签字强拦截」测试合规拦截与审计留痕。
2. **MCP 跨服务 + ABAC 越权拦截（Tab 2）**：顶部切 `P10086 城东民警` 问 `C002 城西盗窃案`（被 ABAC 精准拦截）；再切 `P90001 市局审核员` 重问同一句（放行且身份证自动脱敏为 `330103********4321`）。
3. **法律库增量 Diff 零空窗切换（Tab 3）**：上传 `docs/samples/治安管理处罚法节选_2012v1.txt` 与 `2026v2.txt`，观察发布新版时 `4` 条复用旧向量、`1` 条增量重算、`10` 条旧文档同步软废止。
4. **Neo4j 三层实体对齐图谱（Tab 4）**：分别对 `INQ_9001` 与 `INQ_9003` 跑一次分析后切到 Tab 4，对比 `C001` 的「张伟」与 `C002` 的「张伟」拥有不同 `CASE_*` key（案间隔离），以及 `C001` 中 `李明 ↔ 李铭` 的红色虚线 `SUSPECT_SAME` 对齐边。
5. **Nacos 实时热扩缩 Redisson 配额 & 10 套 Prompt 热更新**：3 份配置模板统一存放在 `docs/nacos/`（`lexguard-common.yaml` / `lexguard-server.yaml` / `lexguard-prompts.yaml`）。打开 `http://127.0.0.1:8848/nacos`（命名空间 `lexguard`），修改 `lexguard-server.yaml` 的 `global: 15 → 20` 或任意 Prompt 发布，回到工作台点右上角「刷新状态」即可即时生效。
6. **红线词表热加载 & 离线 Eval（Tab 5）**：在线新增一条 `STRICT` 词条即时生效，并一键运行黄金评测集回归门禁。
