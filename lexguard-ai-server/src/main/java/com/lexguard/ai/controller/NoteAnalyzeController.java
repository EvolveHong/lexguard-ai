package com.lexguard.ai.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.ai.infrastructure.entity.EvalSampleEntity;
import com.lexguard.ai.infrastructure.mapper.EvalSampleMapper;
import com.lexguard.ai.model.AnalysisModels;
import com.lexguard.ai.service.AnalysisResultStore;
import com.lexguard.ai.service.FourLayerOrchestrator;
import com.lexguard.ai.service.SseSessionManager;
import com.lexguard.ai.service.pipeline.InquestContextLoader;
import com.lexguard.common.api.ApiResponse;
import com.lexguard.common.api.BizException;
import com.lexguard.common.dto.BizContractDtos;
import com.lexguard.common.model.InquestContext;
import com.lexguard.common.model.NoteQaVo;
import com.lexguard.common.util.NoteHtmlParser;
import com.lexguard.common.security.PoliceContextHolder;
import java.util.List;
import com.lexguard.common.security.PolicePrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;
import java.util.UUID;

/**
 * 【平面一：笔录四层智能质检与深度研判】HTTP/SSE 接入层（{@code /api/analyze}）。
 * <p>
 * 完整覆盖笔录分析闭环：异步触发管线 -> SSE 订阅实时结果（支持断线重连补推）-> 告警处置与误报回流 -> 打印前强合规门禁校验。
 */
@RestController
@RequestMapping("/api/analyze")
@RequiredArgsConstructor
public class NoteAnalyzeController {

    private final FourLayerOrchestrator orchestrator;
    private final SseSessionManager sseSessionManager;
    private final AnalysisResultStore resultStore;
    private final EvalSampleMapper evalSampleMapper;
    private final InquestContextLoader contextLoader;
    private final ObjectMapper objectMapper;

    /**
     * HTTP 直触入口（不经消息流）：{@code POST /api/analyze/trigger} — 异步触发四层笔录质检分析。
     * <p>
     * 触发时机：前端点击「仅重新分析」按钮时直连本接口（不修改 MySQL 正文，由 {@link FourLayerOrchestrator#triggerAsync}
     * 拉取 {@code biz-server} 已落盘正文进入 {@code executePipelineInternal}）；
     * 若是点击「保存笔录 / 保存并全量分析 / 结束审讯」，则走事件驱动链路：{@code biz-server} {@code PUT /api/inquest/{id}}
     * → Redis Stream {@code lg:stream:inquest:saved} → {@code InquestSavedEventConsumer}。
     * <p>
     * 返回值：任务受理回执（包含任务 ID、是否命中防抖跳过或配额排队状态）；各层分析结果随后通过 SSE 异步推送。
     */
    @PostMapping("/trigger")
    public ApiResponse<Map<String, Object>> trigger(@RequestBody AnalysisModels.AnalyzeTriggerRequest req) {
        return ApiResponse.ok(orchestrator.triggerAsync(req));
    }

    /**
     * {@code GET /api/analyze/sse/inquest/{inquestId}} — 建立审讯笔录常驻 SSE 实时推送频道（事件驱动默认入口）。
     * <p>
     * 触发时机：前端选中并进入某场审讯笔录工作台时即刻建立长连接；后续每次在 {@code biz-server} 保存笔录经消息流触发分析，
     * 均自动通过本频道连续推送 {@code ANALYSIS_STARTED → NOTE_PARSED → ... → FINAL_SUCCESS}，单轮结束不关闭通道。
     */
    @GetMapping(value = "/sse/inquest/{inquestId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter subscribeInquest(@PathVariable String inquestId,
                                       @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        return sseSessionManager.attachPersistent(SseSessionManager.inquestChannelKey(inquestId), lastEventId);
    }

    /**
     * {@code GET /api/analyze/sse/{clientId}} — 建立笔录质检 SSE 实时推送通道（兼容一次性 clientId 订阅）。
     * <p>
     * 触发时机：支持浏览器自动重连携带 {@code Last-Event-ID} 请求头，
     * 服务端据此从环形事件缓存补推断线期间漏收的阶段事件，防止结果丢失。
     */
    @GetMapping(value = "/sse/{clientId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter subscribe(@PathVariable String clientId,
                                @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        return sseSessionManager.attach(clientId, lastEventId);
    }

    /**
     * {@code GET /api/analyze/latest/{inquestId}} — 读取指定审讯笔录最近一次持久化的分析结果快照（带 ABAC 校验）。
     * <p>
     * 触发时机：前端刷新页面或切换审讯笔录时加载最近一次落盘在 ES 中的质检项、六要素、事实卡与矛盾结论。
     */
    @GetMapping("/latest/{inquestId}")
    public ApiResponse<Map<String, Object>> latest(@PathVariable String inquestId) {
        return ApiResponse.ok(orchestrator.loadLatestAnalysis(inquestId));
    }

    /**
     * {@code POST /api/analyze/dispose} — 处置单条质检/冲突告警（采纳或忽略），并可选回流误报样本。
     * <p>
     * 触发时机：民警在前端质检卡片点击「采纳」「忽略」或勾选「误报回流评测集」时调用。
     * <p>
     * 执行流：若携带 {@code inquestId} 先做实时 ABAC 校验并拉取权威案件上下文与原文段落；
     * 随后更新 ES 中该结果与业务指纹的处置状态（使后续轮次不再重复打扰）；
     * 若 {@code feedbackToEval=true}，则同步向 {@code lg_eval_sample} 写入一条携带真实案由与笔录原文、
     * 默认未启用（{@code enabledFlg=0}）的 {@code ONLINE_FEEDBACK} 样本，待审核标注真值后纳入离线回归评测。
     */
    @PostMapping("/dispose")
    public ApiResponse<Void> dispose(@RequestBody AnalysisModels.DisposeRequest req) {
        BizContractDtos.InquestContextResponse ctxResp = null;
        if (req.getInquestId() != null && !req.getInquestId().isBlank()) {
            ctxResp = contextLoader.loadFullContext(req.getInquestId());
            InquestContext ctx = ctxResp.getContext();
            PolicePrincipal principal = PoliceContextHolder.getPrincipal();
            if (principal == null || !principal.canAccessCase(ctx.getOrgId(), ctx.getOrgPath(), ctx.getHandlerIds())) {
                throw new BizException(403, "无权处置案件 " + ctx.getCaseId() + " 的质检结果（ABAC 权限拦截）");
            }
        }
        String docId = (req.getDocumentId() != null && !req.getDocumentId().isBlank())
                ? req.getDocumentId()
                : (ctxResp != null && ctxResp.getContext() != null ? ctxResp.getContext().getDocumentId() : "");
        // 质检项指纹由服务端按“已落盘最新正文 + 当前偏移”重算“第几次出现”，
        // 不信任前端持有的旧指纹：同行同词先采纳一处后，另一处的出现序号已变化，用旧指纹忽略会失效
        String fingerprint = req.getFingerprint();
        String resultId = req.getResultId();
        if (ctxResp != null && req.getWrongText() != null && !req.getWrongText().isBlank()) {
            List<NoteQaVo> lines = NoteHtmlParser.parseSegments(ctxResp.getRawHtmlSegments());
            String lineText = lines.stream().filter(l -> req.getQaId() != null && req.getQaId().equals(l.getQaId()))
                    .map(NoteQaVo::getPlainText).findFirst().orElse(null);
            fingerprint = AnalysisResultStore.qcFingerprint(docId, req.getQaId(), req.getWrongText(),
                    req.getCheckType(), lineText, req.getStartOffset());
            String freshResultId = "QC_" + fingerprint.substring(0, 12);
            if (resultId != null && !resultId.isBlank() && !resultId.equals(freshResultId)) {
                resultStore.disposeResult(docId, resultId, null, req.getStatus());
            }
            resultId = freshResultId;
        }
        resultStore.disposeResult(docId, resultId, fingerprint, req.getStatus());
        if (req.isFeedbackToEval()) {
            // 将线上误报连同真实案件上下文与笔录原文沉淀为待审核回流样本，默认 enabledFlg=0 防止未标注真值直接污染评测基准
            InquestContext ctx = ctxResp != null ? ctxResp.getContext() : null;
            String segmentsJson = "[]";
            if (ctxResp != null && ctxResp.getRawHtmlSegments() != null) {
                try {
                    segmentsJson = objectMapper.writeValueAsString(ctxResp.getRawHtmlSegments());
                } catch (Exception ignored) {
                }
            }
            EvalSampleEntity sample = new EvalSampleEntity();
            sample.setSampleId("FB_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8));
            sample.setTitle(req.getSampleTitle() == null || req.getSampleTitle().isBlank()
                    ? "线上误报回流样本-" + docId : req.getSampleTitle());
            sample.setCaseType(ctx != null && ctx.getCaseType() != null ? ctx.getCaseType() : "未知案件类型");
            sample.setCaseReason(ctx != null && ctx.getCaseReason() != null ? ctx.getCaseReason() : "未知案由");
            sample.setRecordType(ctx != null && ctx.getRecordType() != null ? ctx.getRecordType() : "讯问笔录");
            sample.setNoteSegmentsJson(segmentsJson);
            sample.setExpectedConflictsJson("[]");
            sample.setExpectedTyposJson("[]");
            sample.setSourceType("ONLINE_FEEDBACK");
            sample.setEnabledFlg(0);
            evalSampleMapper.insert(sample);
        }
        return ApiResponse.ok();
    }

    /**
     * {@code POST /api/analyze/print-check} — 笔录打印前终态合规门禁校验。
     * <p>
     * 触发时机：民警点击「打印笔录」按钮前同步调用；若存在未处置高风险冲突或缺失法定必填要件则拦截并列出清单；
     * 若民警确认并提交 {@code forcePrint=true} 及原因备注，则记录审计日志后放行打印。
     */
    @PostMapping("/print-check")
    public ApiResponse<Map<String, Object>> printCheck(@RequestBody AnalysisModels.PrintCheckRequest req) {
        return ApiResponse.ok(orchestrator.printCheck(req));
    }
}
