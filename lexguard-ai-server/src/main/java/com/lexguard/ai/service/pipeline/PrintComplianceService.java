package com.lexguard.ai.service.pipeline;

import com.lexguard.ai.client.BizInternalClient;
import com.lexguard.ai.model.AnalysisModels;
import com.lexguard.ai.service.AcTypoEngine;
import com.lexguard.ai.service.AnalysisResultStore;
import com.lexguard.common.api.BizException;
import com.lexguard.common.dto.BizContractDtos;
import com.lexguard.common.model.InquestContext;
import com.lexguard.common.model.NoteQaVo;
import com.lexguard.common.security.PoliceContextHolder;
import com.lexguard.common.security.PolicePrincipal;
import com.lexguard.common.util.NoteHtmlParser;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 笔录打印/签字前合规强阻断门禁与审计留痕服务（纯确定性同步校验，0 GPU 消耗，毫秒级响应）。
 *
 * <p>在办案民警点击“打印/签字确认”的最后关口执行两项刚性合规拦截：
 * <ol>
 *   <li><b>未处置红线硬错字拦截</b>：现场跑 L0 AC 自动机 {@code STRICT} 轨道扫描最新笔录，剔除民警已显式忽略的指纹，仍有残留即阻断；</li>
 *   <li><b>必填法定要素缺失拦截</b>：读取 ES 最新一轮六要素核查结论，存在 {@code isRequired == 1 && coverStatus == 0} 即阻断。</li>
 * </ol>
 * <p><b>审计落库铁律</b>：只要触发了违规项（无论常规拦截还是民警填写理由特批强制打印），一律同步写入 {@code biz-server} 的打印合规审计表，确保责任可追溯。
 */
@Service
@RequiredArgsConstructor
public class PrintComplianceService {

    private final InquestContextLoader contextLoader;
    private final AcTypoEngine acTypoEngine;
    private final AnalysisResultStore resultStore;
    private final BizInternalClient bizClient;

    /**
     * 执行打印/签字前合规检查，并在触发阻断项时同步落库不可抵赖的审计记录。
     *
     * @param req 打印检查请求（含 {@code inquestId}、可选前端未保存草稿片段、是否勾选特批强制打印 {@code forcePrint} 及强打说明）
     * @return 检查结果：{@code blocked}（实际是否拦截）、{@code forceAllowed}（是否属于特批强打放行）、
     *         {@code reason}（人类可读阻断汇总）、{@code unresolvedStrictTypos} 与 {@code missingRequiredElements}
     */
    public Map<String, Object> printCheck(AnalysisModels.PrintCheckRequest req) {
        BizContractDtos.InquestContextResponse ctxResp = contextLoader.loadFullContext(req.getInquestId());
        InquestContext ctx = ctxResp.getContext();
        // 0. 实时 ABAC 权限校验：非本案承办民警或上级审核员一律拒绝执行打印前合规核查/强制放行
        PolicePrincipal principal = PoliceContextHolder.getPrincipal();
        if (principal == null) {
            throw new BizException(401, "未携带有效民警身份令牌，拒绝执行打印前合规核查");
        }
        if (!principal.canAccessCase(ctx.getOrgId(), ctx.getOrgPath(), ctx.getHandlerIds())) {
            throw new BizException(403, "无权对案件 " + ctx.getCaseId() + " 执行打印签字核查（ABAC 权限拦截：非本案承办民警或上级审核员）");
        }
        // 优先扫描前端当前待打印的最新编辑态正文；未传入时回退 biz-server 库内已存笔录片段
        List<String> rawSegments = (req.getNoteSegments() != null && !req.getNoteSegments().isEmpty())
                ? req.getNoteSegments()
                : ctxResp.getRawHtmlSegments();
        List<NoteQaVo> lines = NoteHtmlParser.parseSegments(rawSegments);

        // 1. 红线硬错字实时复扫（严格与 AnalysisResultStore 使用一致的 MD5 指纹口径，排除民警已明确“忽略”的误报）
        Set<String> ignored = resultStore.getIgnoredFingerprints(ctx.getDocumentId());
        AcTypoEngine.ScanResult l0 = acTypoEngine.scan(lines, ctx);
        Map<String, String> lineTextByQaId = new java.util.HashMap<>();
        for (NoteQaVo l : lines) {
            lineTextByQaId.put(l.getQaId(), l.getPlainText());
        }
        List<AcTypoEngine.StrictHit> unresolvedTypos = l0.strictHits().stream()
                .filter(h -> {
                    String fp = AnalysisResultStore.qcFingerprint(ctx.getDocumentId(), h.getQaId(), h.getWrongText(), 0,
                            lineTextByQaId.get(h.getQaId()), h.getStartOffset());
                    return !ignored.contains(fp);
                })
                .toList();

        // 2. 必填法定要素核查：从 ES 拉取最近一轮结果，筛选「必填(isRequired=1)且完全未覆盖(coverStatus=0)」的缺项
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

        // 3. 强留痕审计：特批强制放行必须填写明确审计说明；只要存在违规项，一律同步落库至 biz-server 打印审计表
        if (blocked && req.isForcePrint() && (req.getForceRemark() == null || req.getForceRemark().isBlank())) {
            throw new BizException(400, "特批强制打印必须填写明确的审计说明理由");
        }
        if (blocked) {
            bizClient.recordPrintAudit(BizContractDtos.PrintAuditRequest.builder()
                    .documentId(ctx.getDocumentId())
                    .caseId(ctx.getCaseId())
                    .operatorId(principal.userId())
                    .blockReason(reasonSummary)
                    .forceFlag(req.isForcePrint() ? 1 : 0)
                    .forceRemark(req.getForceRemark())
                    .build());
        }

        // 若存在违规项且未勾选特批强打，则前端必须强阻断打印；若勾选特批强打则放行并标记 forceAllowed=true
        return Map.of(
                "blocked", blocked && !req.isForcePrint(),
                "forceAllowed", blocked && req.isForcePrint(),
                "reason", reasonSummary,
                "unresolvedStrictTypos", unresolvedTypos,
                "missingRequiredElements", missingRequired
        );
    }
}
