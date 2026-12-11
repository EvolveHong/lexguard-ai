package com.lexguard.server.controller;

import com.lexguard.common.api.ApiResponse;
import com.lexguard.common.entity.LawDocEntity;
import com.lexguard.common.entity.LawParentEntity;
import com.lexguard.rag.model.LawPublishResult;
import com.lexguard.rag.model.LawSearchTrace;
import com.lexguard.rag.model.LawSplitReport;
import com.lexguard.rag.service.LawHybridSearchService;
import com.lexguard.rag.service.LawVersionService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.LocalDate;
import java.util.List;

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

    @GetMapping("/{docId}/parents")
    public ApiResponse<List<LawParentEntity>> previewParents(@PathVariable Long docId) {
        return ApiResponse.ok(lawVersionService.previewParents(docId));
    }

    @PostMapping("/upload")
    public ApiResponse<LawSplitReport> upload(
            @RequestParam String lawCode,
            @RequestParam String lawName,
            @RequestParam String version,
            @RequestParam(defaultValue = "STATUTE") String docType,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate effectiveDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate expireDate,
            @RequestParam("file") MultipartFile file) throws IOException {
        LawSplitReport report = lawVersionService.uploadAndSplitDraft(
                lawCode, lawName, version, docType, effectiveDate, expireDate,
                file.getOriginalFilename(), file.getInputStream()
        );
        return ApiResponse.ok(report);
    }

    @PostMapping("/publish/{docId}")
    public ApiResponse<LawPublishResult> publish(@PathVariable Long docId) throws IOException {
        return ApiResponse.ok(lawVersionService.publishVersion(docId));
    }

    @GetMapping("/search")
    public ApiResponse<LawSearchTrace> search(
            @RequestParam String query,
            @RequestParam(defaultValue = "5") int topK,
            @RequestParam(defaultValue = "true") boolean rewrite) {
        return ApiResponse.ok(lawHybridSearchService.search(query, List.of(), topK, rewrite));
    }
}
