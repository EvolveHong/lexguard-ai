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
 * 审讯权威上下文加载器（走内部 RPC 平面调 biz-server 8083 获取权威三标识、原文片段与适用六要素字典）。
 */
@Service
@RequiredArgsConstructor
public class InquestContextLoader {

    private final BizInternalClient bizClient;
    private final PromptTemplateProvider promptManager;

    public BizContractDtos.InquestContextResponse loadFullContext(String inquestId) {
        return bizClient.getInquestContext(inquestId);
    }

    public List<BizContractDtos.ElementDictDto> loadApplicableElements(InquestContext ctx) {
        return bizClient.listElements(ctx.getRecordType(), ctx.getCaseReason());
    }

    public String buildSharedSystemPrefix(InquestContext ctx, List<NoteQaVo> lines) {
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
