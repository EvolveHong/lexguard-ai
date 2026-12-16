# LexGuard AI · 智慧笔录法制辅助平台

基于 **Vue 3 + Vite 6（独立前后端分离）** 与 **Java 21 + Spring Boot 3.5 + Spring AI 1.1 + Spring Cloud Alibaba 2025.0（Nacos）+ Redisson 3.52 + Elasticsearch 8.17(IK) + Neo4j 5.26** 落地的公安法制审讯智能辅助系统。

## 一、前后端分离 + 四微服务标准架构（单向无环 · 存储与模型严格隔离）

| 模块 | 技术栈 / 端口 | 职责边界 | AI / 存储归属 |
| :--- | :--- | :--- | :--- |
| `lexguard-web` | **Vue 3 + Vite 6** (`5173`) | **独立前端工程（5 个 SFC 视图组件）**：开发态通过 `vite.config.js` 代理按域分流至 `8081/8083/8084`（生产提供 `nginx.conf.example` 静态部署 + SSE 禁缓冲反代） | 纯前端工程，与后端完全物理分离 |
| `lexguard-common` | Maven JAR | **纯跨服务契约**：`ApiResponse`、`BizException`、JWT/ABAC `PolicePrincipal`、跨服务 DTO、HTML/脱敏/归一化/向量数学工具、`NacosPromptManager`（零 MyBatis、零 Entity） | 无 |
| `lexguard-biz-server` | Spring Boot (`8083`) | **公安基础业务中台**：登录鉴权与统一 ABAC 校验中心、案件/人员/办案区、笔录读写与 ES 投影检索、Neo4j 三层实体对齐图谱、错别字/要素词典（RTopic 实时推送）、打印审计落库 | **0 AI 依赖**；独占 MySQL 业务 6 表 + ES `lg_note_qa` + Neo4j |
| `lexguard-rag-server` | Spring Boot (`8084`) | **法律知识库与检索微服务**：三级漏斗文档解析（DOCX 原生表/嵌图 + PDF 逐页预检 + 可插拔 VLM/Sidecar + Jsoup 跨页表展平）、`AUTO` 智能文档路由（首中尾采样+结构指纹）、多策略父子切片、`DRAFT` 在线 CRUD、增量 Diff 零空窗发布/删除、BM25+kNN+RRF+Rerank 混合精排、`law_id` 核验、统一文本向量化 | **全平台独占** `text-embedding-v4` / `qwen3-rerank` / `Query Rewrite` / `qwen-vl-plus`；独占 MySQL 法规 2 表 + ES `lg_law_parent`/`lg_law_child` |
| `lexguard-mcp-server` | Spring Boot (`8082`) | **纯薄层 MCP 协议网关**：暴露 `STREAMABLE_HTTP` `/mcp` 端点 + `JwtPoliceAuthFilter` + 4 个纯薄 `@Tool` 转发器（透传 JWT、审计、超时、裁剪） | **0 DB / 0 ES / 0 Neo4j / 0 Redis / 0 AI 大模型依赖** |
| `lexguard-ai-server` | Spring Boot (`8081`) | **AI 审讯编排与问答中台（纯后端 API/SSE）**：Workflow 引擎（4 层审讯 DAG、L0 AC 自动机、三级证据重定位、离线 Eval）+ Agent 引擎（100% 走 MCP 流式问答）+ Redisson 三池配额与 Lua 防抖合并槽 | **仅 Chat LLM**（`qwen-flash` / `qwen4-35b-a3b`）；独占 `lg_eval_sample` + ES 分析结果 + Redis |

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
5. **打开工作台**：本地开发 [http://127.0.0.1:5173](http://127.0.0.1:5173) ｜ 云端演示 `http://<your-server-ip>`

## 三、推荐实战演练路径

1. **4 层审讯分析 & Prefix Caching & 原文高亮（Tab 1）**：选择 `INQ_9001` 点击「审讯结束」，观察 L0 `<10ms` 检出「赌咨/诚东派出所」+ L1 触发「询问→讯问」语境规则 + L2 开思考检出 3万/5万 赌资矛盾 + L2-B 调 `8084` 反查权威赌博法条 + Trace 面板查看真实 `cached_tokens` 命中率与 `reasoning_content`。
2. **纯薄层 MCP 网关 + `8083` 统一 ABAC 越权拦截（Tab 2）**：切 `P10086 城东民警` 问 `C002 城西盗窃案`（被 `8083` ABAC 精准拦截）；再切 `P90001 市局审核员` 重问同一句（放行且身份证自动脱敏）。
3. **独立法律知识库微服务与增量 Diff 切换（Tab 3）**：上传法规 Word/PDF/TXT，查看父子切片与 1024 维向量明细、在线修补草稿条文、增量 Diff 发布并体验全链路混合精排 Trace。
4. **Neo4j 三层实体对齐图谱（Tab 4）**：对比 `C001` 与 `C002` 同名「张伟」的案间隔离，以及 `C001` 中 `李明 ↔ 李铭` 的 `SUSPECT_SAME` 疑似同人边。
5. **Nacos 实时热扩缩配额 & 12 套 Prompt 热更新**：配置文件统一存放在 `docs/nacos/`，打开 `http://127.0.0.1:8848/nacos`（命名空间 `lexguard`）在线修改并即时生效。
6. **红线词表毫秒级热加载 & 离线 Eval（Tab 5）**：在线新增 `STRICT` 词条经 Redisson `RTopic` 毫秒级触发 `8081` 重建 AC 自动机，并一键运行黄金评测集回归门禁。
