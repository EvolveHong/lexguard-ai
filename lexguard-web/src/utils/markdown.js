/**
 * Markdown 安全渲染工具模块
 *
 * 职责：
 * - 将 SmartQaView 中大模型流式输出的 Markdown 正文实时转换为 HTML（通过 Vue `v-html` 渲染）；
 * - 启用 GFM 扩展语法并配合 DOMPurify 白名单净化，兼顾法条表格/列表排版与前端 XSS 安全防护。
 */
import { Marked } from 'marked';
import DOMPurify from 'dompurify';

// 配置独立 Marked 解析器实例，避免污染全局默认配置
const marked = new Marked({
  gfm: true,    // 开启 GitHub Flavored Markdown：支持表格、删除线、任务列表与围栏代码块
  breaks: true  // 将单个换行符直接转为 <br>，贴合大模型逐行流式输出时的自然段落阅读体验
});

/**
 * 将大模型流式输出的 Markdown 安全渲染为 HTML。
 * 安全说明：大模型回答或 MCP 工具透传的外部文本可能包含恶意脚本标签或内联事件属性，
 * 在交给 Vue `v-html` 渲染前必须经 DOMPurify 按纯 HTML 白名单彻底净化，防范 XSS 注入攻击。
 *
 * @param {string} source 原始 Markdown 字符串（支持流式未闭合片段）
 * @returns {string} 经过 XSS 净化后的安全 HTML 字符串
 */
export function renderMarkdown(source) {
  if (!source) return '';
  const rawHtml = marked.parse(String(source));
  return DOMPurify.sanitize(rawHtml, {
    // 仅允许安全标准 HTML 标签与属性，剥离 <script>、<iframe>、on* 事件及危险 SVG/MathML 载体
    USE_PROFILES: { html: true }
  });
}
