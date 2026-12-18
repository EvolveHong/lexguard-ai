<script setup>
/**
 * LexGuard AI 智慧笔录法制辅助工作台 —— 根应用壳层组件
 *
 * 模块职责：
 * - 顶部全局指挥栏：提供民警 ABAC 角色模拟切换、Redisson GPU 并发配额池监控、Nacos Prompt 版本计数展示；
 * - 模块导航与状态保活：调度 5 大核心业务视图并通过 `<KeepAlive>` 保留切换 Tab 时的分析/问答上下文。
 *
 * 对接微服务：
 * - lexguard-biz-server（业务中台）：`POST /api/auth/mock-login` 模拟切换民警身份并签发 JWT；
 * - lexguard-ai-server（AI 编排服务）：`GET /api/system/status` 拉取 GPU 配额余量、Prompt 模板集及当前鉴权用户信息。
 */
import { ref, reactive, computed, onMounted } from 'vue';
import { apiJson, jwtToken } from './api/client';
import AnalyzeView from './views/AnalyzeView.vue';
import SmartQaView from './views/SmartQaView.vue';
import LawKbView from './views/LawKbView.vue';
import CaseGraphView from './views/CaseGraphView.vue';
import DictEvalView from './views/DictEvalView.vue';

// ==================== 全局导航与系统遥测状态 ====================
/** 当前激活的一级功能 Tab（analyze | qa | law | graph | eval） */
const activeTab = ref('analyze');
/** 当前选中的模拟民警警号（默认城东派出所主办民警 P10086） */
const selectedRole = ref('P10086');
/** 首次民警身份初始化完成标记：确保子视图挂载前 jwtToken 已就绪，避免首屏触发 401 ABAC 竞态 */
const authReady = ref(false);
/** 身份初始化失败提示（业务中台未启动时透出友好提示） */
const authError = ref('');
/** AI 编排服务实时系统状态：Redisson GPU 信号量配额、Nacos Prompt 版本表、当前解析出的用户信息 */
const sysStatus = reactive({ quotas: null, promptVersions: {}, currentUser: null });

/** 重置演示数据执行中标记 */
const resetting = ref(false);

/**
 * 一键恢复笔录与分析数据到初始种子状态（业务中台依次重置 MySQL 笔录正文/打印审计/回流样本、ES 分析结果、Redis 忽略集、Neo4j 图谱）。
 * 法律知识库与红线词表不受影响。成功后刷新页面以清空全部前端缓存状态。
 */
async function resetDemoData() {
  if (!window.confirm('确定要恢复到初始数据吗？\n\n将不可恢复地清空：笔录修改、质检/矛盾分析结果、事实卡、忽略记录、打印审计、误报回流样本、案件图谱。\n法律知识库和红线词表保留不动。')) return;
  resetting.value = true;
  try {
    const res = await apiJson('/api/admin/reset-demo', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ confirm: 'RESET' })
    });
    const lines = Object.entries(res.steps || {}).map(([k, v]) => `${v.ok ? '✅' : '❌'} ${k}：${v.detail}`);
    window.alert((res.allOk ? '重置完成：\n' : '部分步骤失败：\n') + lines.join('\n'));
    window.location.reload();
  } catch (err) {
    window.alert('重置失败：' + err.message);
  } finally {
    resetting.value = false;
  }
}

/** 内置 3 类 ABAC 联调角色展示文案（覆盖本所主办、跨所越权、市局全市放行三种权限模型） */
const roleLabels = {
  P10086: 'P10086 张警官（城东派出所）',
  P20001: 'P20001 李警官（城西派出所）',
  P90001: 'P90001 王审核员（市局法制）'
};
/** 当前角色的友好显示文案，透传给 SmartQaView 提示当前生效身份 */
const currentRoleLabel = computed(() => roleLabels[selectedRole.value] || selectedRole.value);
/** 已从 Nacos 加载生效的 Prompt 模板总数 */
const promptCount = computed(() => Object.keys(sysStatus.promptVersions || {}).length);

/**
 * 从 AI 编排服务刷新系统运行遥测状态（GPU 配额余量 + Nacos Prompt 版本）。
 * 除顶部“刷新状态”按钮外，审讯分析或流式问答结束后也会通过 `@refresh-status` 触发此方法同步配额归还状态。
 */
async function refreshSystemStatus() {
  try {
    const data = await apiJson('/api/system/status');
    sysStatus.quotas = data.quotas;
    sysStatus.promptVersions = data.promptVersions || {};
    sysStatus.currentUser = data.currentUser;
  } catch (err) {
    console.warn('刷新 AI 编排服务状态失败:', err.message);
  }
}

/**
 * 切换模拟民警身份并刷新全局 JWT：
 * 1. 向 biz-server（业务中台）申请新角色的模拟登录令牌；
 * 2. 写入全局响应式 `jwtToken`，后续所有微服务请求立即自动切换身份；
 * 3. 调用 AI 编排服务刷新系统状态，验证新令牌跨服务解析生效。
 */
async function switchRole() {
  authError.value = '';
  try {
    const data = await apiJson('/api/auth/mock-login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ roleKey: selectedRole.value })
    });
    jwtToken.value = data.token;
    await refreshSystemStatus();
  } catch (err) {
    authError.value = '民警模拟登录失败，请确认 biz-server（业务中台）已启动：' + err.message;
    console.warn(authError.value);
  } finally {
    authReady.value = true;
  }
}

// 首次进入工作台自动以默认民警身份完成模拟登录，保证各业务页面请求具备合法 JWT
onMounted(() => {
  switchRole();
});
</script>

<template>
  <div>
    <!-- 顶部指挥栏：ABAC 角色切换 + Redisson 实时配额 + Nacos 状态 -->
    <header class="topbar">
      <div class="brand">
        <span class="brand-badge">LEXGUARD AI</span>
        <div>
          <div class="brand-title">智慧笔录法制辅助工作台（Vue 3 + Vite 前后端分离）</div>
          <div class="brand-sub">AI 编排 · MCP 网关 · 业务中台 · 法律 RAG · ES 8.17 + IK · Neo4j 5.26 · Redisson · Nacos</div>
        </div>
      </div>
      <div class="topbar-controls">
        <select class="role-select" v-model="selectedRole" @change="switchRole">
          <option value="P10086">👮 P10086 张警官（城东派出所 · 主办）</option>
          <option value="P20001">👮 P20001 李警官（城西派出所 · 跨所越权测试）</option>
          <option value="P90001">⚖️ P90001 王审核员（市局法制支队 · 全市放行）</option>
        </select>
        <span class="telemetry-pill" v-if="sysStatus.quotas">
          GPU池：全局 {{ sysStatus.quotas.globalAvailable }}/{{ sysStatus.quotas.globalMax }}
          · 手动 {{ sysStatus.quotas.manualAvailable }}/{{ sysStatus.quotas.manualMax }}
          · 问答 {{ sysStatus.quotas.qaAvailable }}/{{ sysStatus.quotas.qaMax }}
        </span>
        <span class="telemetry-pill">Nacos Prompt：{{ promptCount }} 套</span>
        <button class="btn btn-sm" @click="refreshSystemStatus">刷新状态</button>
        <button class="btn btn-sm btn-danger" :disabled="resetting" @click="resetDemoData">
          {{ resetting ? '重置中...' : '重置演示数据' }}
        </button>
      </div>
    </header>

    <!-- 5 大功能模块 Tab -->
    <nav class="nav-tabs">
      <button class="nav-tab" :class="{ active: activeTab === 'analyze' }" @click="activeTab = 'analyze'">1. 4层审讯分析 &amp; 原文高亮</button>
      <button class="nav-tab" :class="{ active: activeTab === 'qa' }" @click="activeTab = 'qa'">2. 流式问答 &amp; MCP/ABAC</button>
      <button class="nav-tab" :class="{ active: activeTab === 'law' }" @click="activeTab = 'law'">3. 法律知识库 &amp; 混合检索追踪</button>
      <button class="nav-tab" :class="{ active: activeTab === 'graph' }" @click="activeTab = 'graph'">4. Neo4j 案件关系图谱</button>
      <button class="nav-tab" :class="{ active: activeTab === 'eval' }" @click="activeTab = 'eval'">5. 红线词表热更新 &amp; 离线 Eval</button>
    </nav>

    <!-- 主内容区：待首次模拟登录拿回合法 JWT 后挂载子视图，并使用 KeepAlive 保活各模块实例 -->
    <main class="container">
      <div v-if="authError" class="status-banner danger" style="margin-bottom:12px;">
        <span>{{ authError }}</span>
        <button class="btn btn-sm" @click="switchRole">重试登录</button>
      </div>
      <div v-if="!authReady" class="card muted">正在初始化民警 ABAC 身份令牌...</div>
      <KeepAlive v-else>
        <AnalyzeView v-if="activeTab === 'analyze'" @refresh-status="refreshSystemStatus" />
        <SmartQaView v-else-if="activeTab === 'qa'" :role-label="currentRoleLabel" @refresh-status="refreshSystemStatus" />
        <LawKbView v-else-if="activeTab === 'law'" />
        <CaseGraphView v-else-if="activeTab === 'graph'" />
        <DictEvalView v-else-if="activeTab === 'eval'" />
      </KeepAlive>
    </main>
  </div>
</template>
