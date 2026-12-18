<script setup>
/**
 * 模块 4：Neo4j 案件关系图谱视图
 *
 * 模块职责：
 * - 按案件展示由 L1 审讯事实卡旁路抽取并写入 Neo4j 的人物、地点、机构、物品实体及关系边；
 * - 直观呈现三级实体对齐策略：L1 实名身份证脱敏跨案唯一、L2 无证同名案间隔离、L3 同案同音/形近疑似同一人（红虚线 SUSPECT_SAME）。
 *
 * 对接微服务：
 * - lexguard-biz-server（业务中台）：`GET /api/graph/{caseId}` 拉取指定案件的 Neo4j 节点与关系列表。
 */
import { reactive, computed, watch, onMounted, onActivated } from 'vue';
import { apiJson, jwtToken } from '../api/client';

// ==================== 图谱查询与数据状态 ====================
/** 当前选中案件编号、后端返回的节点/关系边原始数据及 ABAC/网络错误提示 */
const graphState = reactive({ caseId: 'C001', nodes: [], edges: [], error: '' });

/** 向 biz-server（业务中台）拉取当前选中案件的 Neo4j 关系子图（实时校验 ABAC 权限） */
async function loadCaseGraph() {
  graphState.error = '';
  try {
    const data = await apiJson('/api/graph/' + graphState.caseId);
    graphState.nodes = data.nodes || [];
    graphState.edges = data.edges || [];
  } catch (err) {
    // 越权被 ABAC 拒绝或服务异常时立即清空旧案图谱，避免跨案残留误导
    graphState.nodes = [];
    graphState.edges = [];
    graphState.error = err.message || '加载案件关系图谱失败';
  }
}

/**
 * 环形 SVG 图谱坐标布局计算属性：
 * - 以 640×400 画布中心 (320, 200) 为圆心，根据节点总数动态伸缩半径（上限 145px 防止标签越界）；
 * - 单节点直接居中，多节点从正上方 (-π/2) 顺时针等角排布，并建立 posMap 索引；
 * - 过滤掉起止节点缺失的孤立边，为每条关系边补齐 SVG 连线端点 (x1, y1) → (x2, y2)。
 */
const svgGraph = computed(() => {
  const nodes = graphState.nodes;
  const cx = 320, cy = 200, r = Math.min(145, 70 + nodes.length * 12);
  const posMap = {};
  const layoutNodes = nodes.map((n, i) => {
    const angle = (2 * Math.PI * i) / Math.max(1, nodes.length) - Math.PI / 2;
    const x = nodes.length === 1 ? cx : cx + r * Math.cos(angle);
    const y = nodes.length === 1 ? cy : cy + r * Math.sin(angle);
    posMap[n.id] = { x, y };
    return { ...n, x, y };
  });
  const layoutEdges = graphState.edges
    .filter(e => posMap[e.source] && posMap[e.target])
    .map(e => ({
      ...e,
      x1: posMap[e.source].x,
      y1: posMap[e.source].y,
      x2: posMap[e.target].x,
      y2: posMap[e.target].y
    }));
  return { nodes: layoutNodes, edges: layoutEdges };
});

/** 根据实体类型映射节点填充色（人物蓝 / 地点绿 / 机构紫 / 物品橙 / 默认灰） */
function nodeColor(type) {
  return { PERSON: '#2563eb', PLACE: '#059669', ORG: '#7c3aed', ITEM: '#d97706' }[type] || '#475569';
}

/** 按节点 ID 反查实体展示名称，供右侧关系明细表可读显示 */
function nodeNameById(id) {
  return graphState.nodes.find(n => n.id === id)?.name || id;
}

onMounted(loadCaseGraph);
// 父级 App.vue 启用了 KeepAlive，切回本 Tab 或切换顶部民警角色时立即按最新身份刷新图谱与 ABAC 权限
onActivated(loadCaseGraph);
watch(jwtToken, (val, oldVal) => {
  if (val && val !== oldVal) loadCaseGraph();
});
</script>

<template>
  <section class="card">
    <!-- 顶部标题与案件切换栏 -->
    <div class="card-header">
      <h3 class="card-title">Neo4j 案件关系图谱（L1 实名跨案唯一 · L2 无证案间隔离 · L3 同音疑似对齐）</h3>
      <div class="toolbar" style="margin:0;">
        <select class="select" v-model="graphState.caseId" @change="loadCaseGraph">
          <option value="C001">C001（城东赌博案 · 观察张某实名脱敏 + 无证张伟 + 李明↔李铭）</option>
          <option value="C002">C002（城西盗窃案 · 观察另一个张伟独立 entity_key 案间隔离）</option>
        </select>
        <button class="btn btn-primary btn-sm" @click="loadCaseGraph">刷新图谱</button>
      </div>
    </div>

    <div v-if="graphState.error" class="status-banner danger">
      <span>⛔ {{ graphState.error }}</span>
    </div>

    <div class="grid-equal">
      <!-- 左侧：环形 SVG 关系图谱画布 -->
      <div>
        <svg class="svg-wrap" viewBox="0 0 640 400">
          <!-- 先渲染连线层，避免线条覆盖节点圆与文字 -->
          <g v-for="(e, idx) in svgGraph.edges" :key="'e' + idx">
            <line
              :x1="e.x1" :y1="e.y1" :x2="e.x2" :y2="e.y2"
              :stroke="e.suspectSame ? '#dc2626' : '#64748b'"
              :stroke-dasharray="e.suspectSame ? '6,4' : 'none'"
              stroke-width="2"
            />
            <text
              :x="(e.x1 + e.x2) / 2"
              :y="(e.y1 + e.y2) / 2 - 6"
              text-anchor="middle"
              :fill="e.suspectSame ? '#dc2626' : '#334155'"
              font-size="11"
              font-weight="600"
            >
              {{ e.relType }}
            </text>
          </g>
          <!-- 再渲染实体节点圆及脱敏身份证/entity_key 副标签 -->
          <g v-for="n in svgGraph.nodes" :key="n.id">
            <circle :cx="n.x" :cy="n.y" r="26" :fill="nodeColor(n.type)" stroke="#ffffff" stroke-width="2.5" />
            <text :x="n.x" :y="n.y + 4" text-anchor="middle" fill="#fff" font-size="12" font-weight="700">{{ n.name.slice(0, 5) }}</text>
            <text :x="n.x" :y="n.y + 42" text-anchor="middle" fill="#475569" font-size="10" class="mono">
              {{ n.maskedIdNo || n.id.slice(0, 14) }}
            </text>
          </g>
        </svg>
        <p class="muted" style="margin-top:6px;">
          图例：蓝色=人物(PERSON) · 绿色=地点(PLACE) · 橙色=物品/机构 · 红色虚线=L3同案同音/形近疑似同一人（SUSPECT_SAME）。若图谱为空，请先在 Tab 1 对对应笔录执行一次分析。
        </p>
      </div>

      <!-- 右侧：关系边与笔录原话证据出处表 -->
      <div>
        <h4 style="margin:0 0 8px;">图谱关系边与原话出处（共 {{ graphState.edges.length }} 条）</h4>
        <table class="table">
          <thead><tr><th>起点 → 终点</th><th>关系类型</th><th>行号 / 原话证据</th></tr></thead>
          <tbody>
            <tr v-for="(e, i) in graphState.edges" :key="i">
              <td class="mono">{{ nodeNameById(e.source) }} → {{ nodeNameById(e.target) }}</td>
              <td><span class="badge" :class="e.suspectSame ? 'badge-red' : 'badge-blue'">{{ e.relType }}</span></td>
              <td>{{ e.qaId }} {{ e.quote }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </section>
</template>
