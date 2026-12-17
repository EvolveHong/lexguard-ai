/**
 * LexGuard AI 前端应用启动入口
 *
 * 职责：
 * - 创建 Vue 3 应用实例并加载根工作台组件 App.vue；
 * - 引入全局设计系统与组件基础样式表（styles.css）；
 * - 将应用挂载到 index.html 中的 #app 容器节点。
 */
import { createApp } from 'vue';
import App from './App.vue';
// 引入全局主题色、布局网格、徽章、Markdown 渲染及弹窗等公共样式
import './styles.css';

// 创建并挂载 Vue 3 根应用
createApp(App).mount('#app');
