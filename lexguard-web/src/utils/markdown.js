import { Marked } from 'marked';
import DOMPurify from 'dompurify';

const marked = new Marked({
  gfm: true,
  breaks: true
});

/**
 * 将大模型流式输出的 Markdown 安全渲染为 HTML（GFM 表格/引用/列表/代码块 + DOMPurify 防 XSS 注入）。
 */
export function renderMarkdown(source) {
  if (!source) return '';
  const rawHtml = marked.parse(String(source));
  return DOMPurify.sanitize(rawHtml, {
    USE_PROFILES: { html: true }
  });
}
