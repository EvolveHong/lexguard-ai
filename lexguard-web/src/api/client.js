import { ref } from 'vue';

/**
 * 全局民警身份 JWT 响应式状态（跨所有组件共享）
 */
export const jwtToken = ref('');

/**
 * 统一构造请求头（自动附带 Authorization Bearer JWT）
 */
export function authHeaders(extra = {}) {
  const headers = { ...extra };
  if (jwtToken.value) {
    headers.Authorization = 'Bearer ' + jwtToken.value;
  }
  return headers;
}

/**
 * 统一解析后端路径：
 * - 默认走同源相对路径（开发期由 Vite server.proxy 分流至 8081/8083/8084，生产由 Nginx 网关分流）；
 * - 若在 .env 配置了 VITE_AI_BASE / VITE_BIZ_BASE / VITE_RAG_BASE，则自动切换为直连对应地址。
 */
export function resolveApiUrl(url) {
  if (!url || /^https?:\/\//i.test(url)) return url;
  const ragBase = import.meta.env.VITE_RAG_BASE || '';
  const bizBase = import.meta.env.VITE_BIZ_BASE || '';
  const aiBase = import.meta.env.VITE_AI_BASE || '';

  if (url.startsWith('/api/law') || url.startsWith('/api/rag')) {
    return ragBase + url;
  }
  if (
    url.startsWith('/api/auth') ||
    url.startsWith('/api/inquest') ||
    url.startsWith('/api/dict') ||
    url.startsWith('/api/graph') ||
    url.startsWith('/api/biz')
  ) {
    return bizBase + url;
  }
  return aiBase + url;
}

/**
 * 统一 JSON API 请求封装（校验 ApiResponse.code === 200 并解包 data）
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
