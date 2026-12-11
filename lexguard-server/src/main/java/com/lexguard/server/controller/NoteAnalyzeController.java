package com.lexguard.server.controller;

import com.lexguard.common.api.ApiResponse;
import com.lexguard.common.entity.EvalSampleEntity;
import com.lexguard.server.mapper.EvalSampleMapper;
import com.lexguard.server.model.AnalysisModels;
import com.lexguard.server.service.FourLayerOrchestrator;
import com.lexguard.server.service.NoteProjectionAndResultStore;
import com.lexguard.server.service.SseSessionManager;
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

@RestController
@RequestMapping("/api/analyze")
@RequiredArgsConstructor
public class NoteAnalyzeController {

    private final FourLayerOrchestrator orchestrator;
    private final SseSessionManager sseSessionManager;
    private final NoteProjectionAndResultStore resultStore;
    private final EvalSampleMapper evalSampleMapper;

    @PostMapping("/trigger")
    public ApiResponse<Map<String, Object>> trigger(@RequestBody AnalysisModels.AnalyzeTriggerRequest req) {
        return ApiResponse.ok(orchestrator.triggerAsync(req));
    }

    @GetMapping(value = "/sse/{clientId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter subscribe(@PathVariable String clientId,
                                @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        return sseSessionManager.attach(clientId, lastEventId);
    }

    @PostMapping("/dispose")
    public ApiResponse<Void> dispose(@RequestBody AnalysisModels.DisposeRequest req) {
        resultStore.disposeResult(req.getDocumentId(), req.getResultId(), req.getFingerprint(), req.getStatus());
        if (req.isFeedbackToEval()) {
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

    @PostMapping("/print-check")
    public ApiResponse<Map<String, Object>> printCheck(@RequestBody AnalysisModels.PrintCheckRequest req) {
        return ApiResponse.ok(orchestrator.printCheck(req));
    }
}
