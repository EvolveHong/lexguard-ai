package com.lexguard.ai.controller;

import com.lexguard.ai.infrastructure.entity.EvalSampleEntity;
import com.lexguard.ai.infrastructure.mapper.EvalSampleMapper;
import com.lexguard.ai.model.AnalysisModels;
import com.lexguard.ai.service.AnalysisResultStore;
import com.lexguard.ai.service.FourLayerOrchestrator;
import com.lexguard.ai.service.SseSessionManager;
import com.lexguard.common.api.ApiResponse;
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

    /**
     * {@code POST /api/analyze/trigger} — 异步触发四层笔录质检分析。
     * <p>
     * 触发时机：前端编辑器自动保存（{@code triggerType=1}）、民警手动点击「立即分析」（{@code triggerType=2}）
     * 或点击「结束审讯」（{@code triggerType=3}）时调用。
     * <p>
     * 返回值：任务受理回执（包含任务 ID、是否命中防抖跳过或配额排队状态）；各层分析结果随后通过 SSE 异步推送。
     */
    @PostMapping("/trigger")
    public ApiResponse<Map<String, Object>> trigger(@RequestBody AnalysisModels.AnalyzeTriggerRequest req) {
        return ApiResponse.ok(orchestrator.triggerAsync(req));
    }

    /**
     * {@code GET /api/analyze/sse/{clientId}} — 建立笔录质检 SSE 实时推送通道。
     * <p>
     * 触发时机：前端进入笔录工作台时以唯一 {@code clientId} 订阅；支持浏览器自动重连携带 {@code Last-Event-ID} 请求头，
     * 服务端据此从环形事件缓存补推断线期间漏收的阶段事件，防止结果丢失。
     */
    @GetMapping(value = "/sse/{clientId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter subscribe(@PathVariable String clientId,
                                @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        return sseSessionManager.attach(clientId, lastEventId);
    }

    /**
     * {@code POST /api/analyze/dispose} — 处置单条质检/冲突告警（采纳或忽略），并可选回流误报样本。
     * <p>
     * 触发时机：民警在前端质检卡片点击「采纳」「忽略」或勾选「误报回流评测集」时调用。
     * <p>
     * 执行流：先更新 ES 中该结果与业务指纹的处置状态（使后续轮次不再重复打扰）；
     * 若 {@code feedbackToEval=true}，则同步向 {@code lg_eval_sample} 写入一条默认未启用（{@code enabledFlg=0}）的
     * {@code ONLINE_FEEDBACK} 样本，待法制/算法人员补全期望真值并审核启用后纳入回归评测闭环。
     */
    @PostMapping("/dispose")
    public ApiResponse<Void> dispose(@RequestBody AnalysisModels.DisposeRequest req) {
        resultStore.disposeResult(req.getDocumentId(), req.getResultId(), req.getFingerprint(), req.getStatus());
        if (req.isFeedbackToEval()) {
            // 将线上误报沉淀为待审核回流样本，默认 enabledFlg=0 防止未标注数据直接污染离线评测基准
            EvalSampleEntity sample = new EvalSampleEntity();
            sample.setSampleId("FB_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8));
            sample.setTitle(req.getSampleTitle() == null || req.getSampleTitle().isBlank()
                    ? "线上误报回流样本-" + req.getDocumentId() : req.getSampleTitle());
            sample.setCaseType("行政案件");
            sample.setCaseReason("赌博");
            sample.setRecordType("讯问笔录");
            sample.setNoteSegmentsJson("[]");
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
