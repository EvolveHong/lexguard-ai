/**
 * LexGuard AI 前端 Vite 构建与开发网关代理配置
 *
 * 职责：
 * - 启动 Vue 3 前端本地开发服务器（固定 127.0.0.1:5173，避免端口漂移导致后端 CORS 配置失配）；
 * - 在开发期模拟生产 Nginx / API Gateway 的按前缀分流规则，将 `/api/**` 请求透明转发至三大后端微服务：
 *   1. lexguard-rag-server (:8084) —— 法律知识库解析切片、版本 Diff 发布、向量化与混合检索精排
 *   2. lexguard-biz-server (:8083) —— 民警模拟登录/ABAC 鉴权、笔录原文管理、红线词表维护、Neo4j 案件图谱
 *   3. lexguard-ai-server  (:8081) —— 4 层审讯分析 SSE、案件级流式智能问答、离线 Eval、配额/Prompt 监控
 *
 * 注意：Vite 代理按对象键定义顺序匹配，因此更具体的微服务前缀必须写在兜底的 `/api` 之前。
 */
import { defineConfig } from 'vite';
import vue from '@vitejs/plugin-vue';

export default defineConfig({
  plugins: [vue()],
  server: {
    host: '127.0.0.1',
    port: 5173,
    // 端口被占用时直接报错而非顺延，确保联调地址与后端白名单一致
    strictPort: true,
    proxy: {
      // ---------- 1. 转发至独立 RAG 微服务 (:8084) ----------
      // 法律文档异步解析/切片/发布与混合检索，隔离大文件解析与向量计算开销
      '/api/law': {
        target: 'http://127.0.0.1:8084',
        changeOrigin: true
      },
      '/api/rag': {
        target: 'http://127.0.0.1:8084',
        changeOrigin: true
      },

      // ---------- 2. 转发至核心业务与鉴权微服务 (:8083) ----------
      // 民警角色模拟登录与 JWT 签发（ABAC 身份源头）
      '/api/auth': {
        target: 'http://127.0.0.1:8083',
        changeOrigin: true
      },
      // 审讯笔录列表与原始富文本段落查询
      '/api/inquest': {
        target: 'http://127.0.0.1:8083',
        changeOrigin: true
      },
      // AC 自动机红线/语境词表维护（变更后通过 Redis RTopic 广播给 8081 热加载）
      '/api/dict': {
        target: 'http://127.0.0.1:8083',
        changeOrigin: true
      },
      // Neo4j 案件实体关系图谱查询
      '/api/graph': {
        target: 'http://127.0.0.1:8083',
        changeOrigin: true
      },
      // 其余通用办案业务接口
      // 演示环境运维：一键重置笔录与分析数据
      '/api/admin': {
        target: 'http://127.0.0.1:8083',
        changeOrigin: true
      },
      '/api/biz': {
        target: 'http://127.0.0.1:8083',
        changeOrigin: true
      },

      // ---------- 3. 兜底转发至 AI 编排微服务 (:8081) ----------
      // 承接 /api/analyze、/api/qa、/api/eval、/api/system、/api/health 等其余全部接口
      '/api': {
        target: 'http://127.0.0.1:8081',
        changeOrigin: true
      }
    }
  }
});
