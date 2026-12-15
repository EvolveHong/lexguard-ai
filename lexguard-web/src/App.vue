<script setup>
import { ref, reactive, computed, onMounted } from 'vue';
import { apiJson, jwtToken } from './api/client';
import AnalyzeView from './views/AnalyzeView.vue';
import SmartQaView from './views/SmartQaView.vue';
import LawKbView from './views/LawKbView.vue';
import CaseGraphView from './views/CaseGraphView.vue';
import DictEvalView from './views/DictEvalView.vue';

const activeTab = ref('analyze');
const selectedRole = ref('P10086');
const sysStatus = reactive({ quotas: null, promptVersions: {}, currentUser: null });

const roleLabels = {
  P10086: 'P10086 张警官（城东派出所）',
  P20001: 'P20001 李警官（城西派出所）',
  P90001: 'P90001 王审核员（市局法制）'
};
const currentRoleLabel = computed(() => roleLabels[selectedRole.value] || selectedRole.value);
const promptCount = computed(() => Object.keys(sysStatus.promptVersions || {}).length);

async function refreshSystemStatus() {
  try {
    const data = await apiJson('/api/system/status');
    sysStatus.quotas = data.quotas;
    sysStatus.promptVersions = data.promptVersions || {};
    sysStatus.currentUser = data.currentUser;
  } catch (err) {
    console.warn('刷新 AI 服务(8081)状态失败:', err.message);
  }
}

async function switchRole() {
  try {
    const data = await apiJson('/api/auth/mock-login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ roleKey: selectedRole.value })
    });
    jwtToken.value = data.token;
    await refreshSystemStatus();
  } catch (err) {
    console.warn('民警模拟登录(8083)失败，请确认 biz-server 已启动:', err.message);
  }
}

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
          <div class="brand-sub">AI(:8081) · MCP(:8082) · BIZ(:8083) · RAG(:8084) · ES 8.17 + IK · Neo4j 5.26 · Redisson · Nacos</div>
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

    <main class="container">
      <KeepAlive>
        <AnalyzeView v-if="activeTab === 'analyze'" @refresh-status="refreshSystemStatus" />
        <SmartQaView v-else-if="activeTab === 'qa'" :role-label="currentRoleLabel" @refresh-status="refreshSystemStatus" />
        <LawKbView v-else-if="activeTab === 'law'" />
        <CaseGraphView v-else-if="activeTab === 'graph'" />
        <DictEvalView v-else-if="activeTab === 'eval'" />
      </KeepAlive>
    </main>
  </div>
</template>
