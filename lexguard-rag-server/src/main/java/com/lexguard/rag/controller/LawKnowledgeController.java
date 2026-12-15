package com.lexguard.rag.controller;

import com.lexguard.common.api.ApiResponse;
import com.lexguard.rag.entity.LawDocEntity;
import com.lexguard.rag.entity.LawParentEntity;
import com.lexguard.rag.model.LawPublishResult;
import com.lexguard.rag.model.LawSearchTrace;
import com.lexguard.rag.model.LawSplitReport;
import com.lexguard.rag.service.LawHybridSearchService;
import com.lexguard.rag.service.LawVersionService;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 法律知识库对外 REST 接口（前端 Vue 3 Tab 3 直连 8084）。
 */
@RestController
@RequestMapping("/api/law")
@RequiredArgsConstructor
public class LawKnowledgeController {

    private final LawVersionService lawVersionService;
    private final LawHybridSearchService lawHybridSearchService;

    @GetMapping("/list")
    public ApiResponse<List<LawDocEntity>> listDocs() {
        return ApiResponse.ok(lawVersionService.listLawDocs());
    }

    @GetMapping("/stats")
    public ApiResponse<Map<String, Object>> stats() {
        return ApiResponse.ok(lawVersionService.knowledgeStats());
    }

    @GetMapping("/{docId}/parents")
    public ApiResponse<List<LawParentEntity>> previewParents(@PathVariable Long docId) {
        return ApiResponse.ok(lawVersionService.previewParents(docId));
    }

    @Data
    public static class DraftParentEditRequest {
        private String parentId;
        private String chapterTitle;
        private String articleNo;
        private Double articleSeq;
        private String fullText;
    }

    @GetMapping("/{docId}/chunks")
    public ApiResponse<Map<String, Object>> inspectChunks(@PathVariable Long docId) {
        return ApiResponse.ok(lawVersionService.inspectDocChunks(docId));
    }

    @PostMapping("/{docId}/parents")
    public ApiResponse<Map<String, Object>> saveDraftParent(@PathVariable Long docId,
                                                            @RequestBody DraftParentEditRequest req) {
        return ApiResponse.ok(lawVersionService.saveOrUpdateDraftParent(
                docId, req.getParentId(), req.getChapterTitle(), req.getArticleNo(), req.getArticleSeq(), req.getFullText()
        ));
    }

    @DeleteMapping("/{docId}/parents/{parentId}")
    public ApiResponse<Map<String, Object>> deleteDraftParent(@PathVariable Long docId,
                                                              @PathVariable String parentId) {
        return ApiResponse.ok(lawVersionService.deleteDraftParent(docId, parentId));
    }

    @PostMapping("/upload")
    public ApiResponse<LawSplitReport> upload(
            @RequestParam String lawCode,
            @RequestParam String lawName,
            @RequestParam String version,
            @RequestParam(defaultValue = "AUTO") String docType,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate effectiveDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate expireDate,
            @RequestParam("file") MultipartFile file) throws IOException {
        // 统一全异步受理：20ms 落库 PARSING 立即返回，后台双隔离线程池全量解析/分类/切分后翻转 DRAFT
        LawSplitReport report = lawVersionService.submitAsyncUpload(
                lawCode, lawName, version, docType, effectiveDate, expireDate,
                file.getOriginalFilename(), file.getInputStream()
        );
        return ApiResponse.ok(report);
    }

    @PostMapping("/publish/{docId}")
    public ApiResponse<LawPublishResult> publish(@PathVariable Long docId) throws IOException {
        return ApiResponse.ok(lawVersionService.publishVersion(docId));
    }

    @DeleteMapping("/{docId}")
    public ApiResponse<Map<String, Object>> deleteDoc(@PathVariable Long docId,
                                                      @RequestParam(defaultValue = "false") boolean force) throws IOException {
        return ApiResponse.ok(lawVersionService.deleteLawVersion(docId, force));
    }

    @GetMapping("/search")
    public ApiResponse<LawSearchTrace> search(
            @RequestParam String query,
            @RequestParam(defaultValue = "5") int topK,
            @RequestParam(defaultValue = "true") boolean rewrite) {
        return ApiResponse.ok(lawHybridSearchService.search(query, List.of(), topK, rewrite));
    }
}
