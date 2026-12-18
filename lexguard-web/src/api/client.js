/**
 * 前端统一 API 请求与 JWT 鉴权客户端
 *
 * 职责：
 * - 维护跨所有页面共享的民警 JWT 令牌状态（由 App.vue 调用业务中台模拟登录后写入）；
 * - 统一管理多微服务路径解析（同时支持开发代理/网关同源模式与 .env 直连模式）；
 * - 为所有 fetch 请求自动注入 `Authorization: Bearer <jwt>` 请求头，实现 ai-server / biz-server / rag-server 全链路 ABAC 身份透传；
 * - 统一校验并解包后端 `ApiResponse<T> { code, message, data }` 响应结构。
 */
import { ref } from 'vue';

/**
 * 全局民警身份 JWT 响应式状态（跨所有组件共享）
 * 保存在内存中；页面刷新后由 App.vue onMounted 自动执行默认角色模拟登录重新签发。
 */
export const jwtToken = ref('');

/**
 * 统一构造请求头（自动附带 Authorization Bearer JWT）
 * - 供 apiJson 以及 SmartQaView 原生 fetch 流式接口复用；
 * - 注：浏览器原生 EventSource 不支持自定义 Header，AnalyzeView 的 SSE 连接改用 URL `?token=` 透传。
 *
 * @param {Record<string, string>} extra 调用方附加的自定义请求头（如 Content-Type）
 * @returns {Record<string, string>} 合并鉴权头后的完整请求头对象
 */
export function authHeaders(extra = {}) {
  const headers = { ...extra };
  if (jwtToken.value) {
    headers.Authorization = 'Bearer ' + jwtToken.value;
  }
  return headers;
}

/**
 * 统一解析多微服务后端请求路径（分流规则与 vite.config.js / 生产 Nginx 保持严格一致）：
 * - 开发代理 / 生产网关模式（默认）：环境变量均为空，返回同源相对路径 `/api/...`，由代理层转发免跨域；
 * - 直连模式：若在 `.env` 配置了 `VITE_RAG_BASE` / `VITE_BIZ_BASE` / `VITE_AI_BASE`（分别指向 `rag-server` / `biz-server` / `ai-server` 网关或服务地址），按前缀自动拼接对应服务地址。
 *
 * @param {string} url 相对 API 路径（如 `/api/law/list`）或完整 URL
 * @returns {string} 可直接交给 fetch / EventSource 使用的最终地址
 */
export function resolveApiUrl(url) {
  // 空路径或已是绝对 HTTP(S) 地址时原样返回，避免重复拼接基地址
  if (!url || /^https?:\/\//i.test(url)) return url;

  const ragBase = import.meta.env.VITE_RAG_BASE || '';
  const bizBase = import.meta.env.VITE_BIZ_BASE || '';
  const aiBase = import.meta.env.VITE_AI_BASE || '';

  // 法规知识库与混合检索 -> lexguard-rag-server（法律检索服务）
  if (url.startsWith('/api/law') || url.startsWith('/api/rag')) {
    return ragBase + url;
  }
  // 民警鉴权、笔录原文、红线词表、案件图谱与业务接口 -> lexguard-biz-server（业务中台）
  if (
    url.startsWith('/api/auth') ||
    url.startsWith('/api/inquest') ||
    url.startsWith('/api/dict') ||
    url.startsWith('/api/graph') ||
    url.startsWith('/api/admin') ||
    url.startsWith('/api/biz')
  ) {
    return bizBase + url;
  }
  // 审讯分析、流式问答、离线评测与系统状态监控 -> lexguard-ai-server（AI 编排服务）
  return aiBase + url;
}

/**
 * 统一 JSON API 请求封装：
 * 1. 自动按微服务路由解析 URL 并附加 JWT 鉴权头；
 * 2. 解析后端统一包装对象 `ApiResponse { code, message, data }`；
 * 3. 仅当 `code === 200` 时解包返回 `data`，否则抛出携带后端业务提示的 Error。
 *
 * @param {string} url 后端 API 路径
 * @param {RequestInit} opts fetch 配置项（method、headers、body 等）
 * @returns {Promise<any>} 解包后的业务数据 `json.data`
 */
export async function apiJson(url, opts = {}) {
  const resp = await fetch(resolveApiUrl(url), {
    ...opts,
    headers: authHeaders(opts.headers || {})
  });
  const json = await resp.json();
  if (json.code !== 200) {
    throw new Error(json.message || '请求失败');
  }
  return json.data;
}
