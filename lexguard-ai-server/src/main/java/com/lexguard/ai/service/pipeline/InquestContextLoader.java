package com.lexguard.ai.service.pipeline;

import com.lexguard.ai.client.BizInternalClient;
import com.lexguard.common.dto.BizContractDtos;
import com.lexguard.common.dto.RagContractDtos;
import com.lexguard.common.model.InquestContext;
import com.lexguard.common.model.NoteQaVo;
import com.lexguard.common.prompt.PromptTemplateProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 审讯权威上下文加载器与 Prefix Caching 共享前缀构建器。
 *
 * <p>职责：
 * <ul>
 *   <li>通过内部确定性 RPC 直调 {@code biz-server} 获取权威三标识（{@code inquestId/documentId/caseId}）、笔录原文片段及适用六要素字典；</li>
 *   <li>构建整轮分析跨 L1/L2/L3 完全一致的静态 {@code systemPrompt}，配合大模型 Prefix Caching 机制最大化 KV Cache 复用率、压低 TTFT 与调用成本；</li>
 *   <li>统一格式化 {@code rag-server} 检索返回的现行有效法条，供涉法质检（W3）与智能量裁（L2-B）注入 Prompt。</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class InquestContextLoader {

    private final BizInternalClient bizClient;
    private final PromptTemplateProvider promptManager;

    /**
     * 按审讯 ID 从 {@code biz-server} 拉取完整权威上下文（基础三标识、最新已存笔录 HTML 片段、适用六要素字典）。
     */
    public BizContractDtos.InquestContextResponse loadFullContext(String inquestId) {
        return bizClient.getInquestContext(inquestId);
    }

    /**
     * 按笔录类型与案由拉取适用的六要素核查字典（离线评测或按需刷新场景使用）。
     */
    public List<BizContractDtos.ElementDictDto> loadApplicableElements(InquestContext ctx) {
        return bizClient.listElements(ctx.getRecordType(), ctx.getCaseReason());
    }

    /**
     * 构建 <b>Prefix Caching 共享静态系统前缀</b>（渲染 {@code SYSTEM_SHARED_PREFIX} 模板）。
     *
     * <p>布局原则：将本轮分析中保持不变的案件背景（案件性质/案由/笔录类型/人员信息）与带 {@code [qaId]} 行锚点的完整笔录原文
     * 全部收敛至 {@code systemPrompt}，而把各任务差异化指令（如 W1 命中的语境规则、W2 要素字典、W3/L2 检索法条、L2/L3 上游结论）
     * 放在各自的 {@code userPrompt} 中。这样 L1-W1/W2/W3、L2-A/B、L3-A/B 最多 7 次大模型调用均可字节级命中同一份 KV Cache 前缀。
     *
     * @param ctx   审讯权威上下文
     * @param lines 已解析纯文本的笔录问答行列表
     * @return 供 L1/L2/L3 全部节点共享的静态 {@code systemPrompt}
     */
    public String buildSharedSystemPrefix(InquestContext ctx, List<NoteQaVo> lines) {
        // 每行前置 [qaId] 锚点，便于模型精准回传引文所在问答行 ID（再由 EvidenceLocateService 二次校偏）
        String notePlainLines = lines.stream()
                .map(l -> "[" + l.getQaId() + "] " + l.getPlainText())
                .collect(Collectors.joining("\n"));
        return promptManager.render("SYSTEM_SHARED_PREFIX", Map.of(
                "caseType", ctx.getCaseType(),
                "caseReason", ctx.getCaseReason(),
                "recordType", ctx.getRecordType(),
                "personName", ctx.getPersonName(),
                "personRole", ctx.getPersonRole(),
                "notePlainLines", notePlainLines
        ));
    }

    /**
     * 将 {@code rag-server} 检索返回的 Top-K 现行有效法条格式化为带编号、版本、生效日期与条号的清晰文本，
     * 供模型作为“闭卷权威法源”直接引用，杜绝凭记忆编造法条。
     */
    public static String formatRagLaws(List<RagContractDtos.LawSearchHitDto> hits) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < hits.size(); i++) {
            RagContractDtos.LawSearchHitDto h = hits.get(i);
            sb.append(i + 1).append(". 《").append(h.getLawName()).append("》（")
                    .append(h.getVersion()).append("，生效日期：").append(h.getEffectiveDate()).append("）")
                    .append(h.getArticleNo()).append("：\n")
                    .append(h.getFullText()).append("\n");
        }
        return sb.toString();
    }
}
