package com.lexguard.ai.service.pipeline;

import com.lexguard.ai.client.BizInternalClient;
import com.lexguard.ai.model.AnalysisModels;
import com.lexguard.ai.service.AcTypoEngine;
import com.lexguard.ai.service.AnalysisResultStore;
import com.lexguard.common.dto.BizContractDtos;
import com.lexguard.common.model.InquestContext;
import com.lexguard.common.model.NoteQaVo;
import com.lexguard.common.security.PoliceContextHolder;
import com.lexguard.common.security.PolicePrincipal;
import com.lexguard.common.util.NoteHtmlParser;
import com.lexguard.common.util.PiiMaskUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class PrintComplianceService {

    private final InquestContextLoader contextLoader;
    private final AcTypoEngine acTypoEngine;
    private final AnalysisResultStore resultStore;
    private final BizInternalClient bizClient;

    public Map<String, Object> printCheck(AnalysisModels.PrintCheckRequest req) {
        BizContractDtos.InquestContextResponse ctxResp = contextLoader.loadFullContext(req.getInquestId());
        InquestContext ctx = ctxResp.getContext();
        List<String> rawSegments = (req.getNoteSegments() != null && !req.getNoteSegments().isEmpty())
                ? req.getNoteSegments()
                : ctxResp.getRawHtmlSegments();
        List<NoteQaVo> lines = NoteHtmlParser.parseSegments(rawSegments);

        Set<String> ignored = resultStore.getIgnoredFingerprints(ctx.getDocumentId());
        AcTypoEngine.ScanResult l0 = acTypoEngine.scan(lines, ctx);
        List<AcTypoEngine.StrictHit> unresolvedTypos = l0.strictHits().stream()
                .filter(h -> {
                    String fp = PiiMaskUtil.md5Hex(ctx.getDocumentId() + "|" + h.getQaId() + "|" + h.getWrongText() + "|0");
                    return !ignored.contains(fp);
                })
                .toList();

        List<AnalysisModels.ElementCheckItem> missingRequired = resultStore.loadLatestElements(ctx.getDocumentId()).stream()
                .filter(e -> e.getIsRequired() == 1 && e.getCoverStatus() == 0)
                .toList();

        boolean blocked = !unresolvedTypos.isEmpty() || !missingRequired.isEmpty();
        List<String> reasons = new ArrayList<>();
        if (!unresolvedTypos.isEmpty()) {
            reasons.add("存在 " + unresolvedTypos.size() + " 处未处置红线硬错字："
                    + unresolvedTypos.stream().map(h -> h.getWrongText() + "->" + h.getSuggestText()).collect(Collectors.joining("、")));
        }
        if (!missingRequired.isEmpty()) {
            reasons.add("缺失 " + missingRequired.size() + " 项必填法定要素："
                    + missingRequired.stream().map(AnalysisModels.ElementCheckItem::getElementName).collect(Collectors.joining("、")));
        }
        String reasonSummary = reasons.isEmpty() ? "通过全部打印前合规检查" : String.join("；", reasons);

        if (blocked) {
            PolicePrincipal principal = PoliceContextHolder.getPrincipal();
            bizClient.recordPrintAudit(BizContractDtos.PrintAuditRequest.builder()
                    .documentId(ctx.getDocumentId())
                    .caseId(ctx.getCaseId())
                    .operatorId(principal == null ? "UNKNOWN" : principal.userId())
                    .blockReason(reasonSummary)
                    .forceFlag(req.isForcePrint() ? 1 : 0)
                    .forceRemark(req.getForceRemark())
                    .build());
        }

        return Map.of(
                "blocked", blocked && !req.isForcePrint(),
                "forceAllowed", blocked && req.isForcePrint(),
                "reason", reasonSummary,
                "unresolvedStrictTypos", unresolvedTypos,
                "missingRequiredElements", missingRequired
        );
    }
}
