import { defineConfig } from 'vite';
import vue from '@vitejs/plugin-vue';

/**
 * Vite 开发网关代理配置（对齐生产 Nginx / API Gateway 路径分流）：
 * - /api/law, /api/rag                          -> lexguard-rag-server (:8084)
 * - /api/auth, /api/inquest, /api/dict, /api/graph, /api/biz -> lexguard-biz-server (:8083)
 * - /api/analyze, /api/qa, /api/eval, /api/system, /api/health -> lexguard-ai-server (:8081)
 */
export default defineConfig({
  plugins: [vue()],
  server: {
    host: '127.0.0.1',
    port: 5173,
    strictPort: true,
    proxy: {
      '/api/law': {
        target: 'http://127.0.0.1:8084',
        changeOrigin: true
      },
      '/api/rag': {
        target: 'http://127.0.0.1:8084',
        changeOrigin: true
      },
      '/api/auth': {
        target: 'http://127.0.0.1:8083',
        changeOrigin: true
      },
      '/api/inquest': {
        target: 'http://127.0.0.1:8083',
        changeOrigin: true
      },
      '/api/dict': {
        target: 'http://127.0.0.1:8083',
        changeOrigin: true
      },
      '/api/graph': {
        target: 'http://127.0.0.1:8083',
        changeOrigin: true
      },
      '/api/biz': {
        target: 'http://127.0.0.1:8083',
        changeOrigin: true
      },
      '/api': {
        target: 'http://127.0.0.1:8081',
        changeOrigin: true
      }
    }
  }
});
