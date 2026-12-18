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
 * 法律知识库管理与在线检索调试对外 REST 控制器（供前端 Vue 3 Tab 3 直连法律检索服务）。
 * <p>提供法规版本清单、存储统计、父子切片透视、草稿态条文在线增删改、全异步文档上传受理、
 * 零空窗发布上线、版本清理以及混合检索演练接口。
 */
@RestController
@RequestMapping("/api/law")
@RequiredArgsConstructor
public class LawKnowledgeController {

    private final LawVersionService lawVersionService;
    private final LawHybridSearchService lawHybridSearchService;

    /**
     * 查询所有法律文档版本清单（按创建时间倒序，包含 PARSING/DRAFT/ACTIVE/DEPRECATED/PARSE_FAILED 全状态）。
     */
    @GetMapping("/list")
    public ApiResponse<List<LawDocEntity>> listDocs() {
        return ApiResponse.ok(lawVersionService.listLawDocs());
    }

    /**
     * 获取 MySQL 版本状态分布与 ES 父子索引文档数量的实时知识库统计概览。
     */
    @GetMapping("/stats")
    public ApiResponse<Map<String, Object>> stats() {
        return ApiResponse.ok(lawVersionService.knowledgeStats());
    }

    /**
     * 按条号序号升序预览指定文档版本的全部父条文记录（来自 MySQL 主存）。
     */
    @GetMapping("/{docId}/parents")
    public ApiResponse<List<LawParentEntity>> previewParents(@PathVariable Long docId) {
        return ApiResponse.ok(lawVersionService.previewParents(docId));
    }

    /**
     * 草稿态父条文在线编辑/补录请求体（仅 {@code DRAFT} 状态版本允许提交）。
     */
    @Data
    public static class DraftParentEditRequest {
        /** 待修改的父条文 ID；为空时表示在当前草稿中手动补录一条新条文 */
        private String parentId;
        /** 所属章/节标题（可选，切分子块时作为前缀注入） */
        private String chapterTitle;
        /** 条号或逻辑段标题（必填，如“第十五条”） */
        private String articleNo;
        /** 排序数值序号（可选，留空时自动由条号解析或顺延） */
        private Double articleSeq;
        /** 完整条文正文（必填，保存后自动重算 MD5 articleHash） */
        private String fullText;
    }

    /**
     * 透视指定文档版本的父子切片树与 1024 维向量状态（已发布读 ES 真实数据，草稿态实时模拟切分预览）。
     */
    @GetMapping("/{docId}/chunks")
    public ApiResponse<Map<String, Object>> inspectChunks(@PathVariable Long docId) {
        return ApiResponse.ok(lawVersionService.inspectDocChunks(docId));
    }

    /**
     * 草稿态在线编辑已有父条文或补录漏切条文，保存后自动重算哈希与漏条审计结果并返回最新切片视图。
     */
    @PostMapping("/{docId}/parents")
    public ApiResponse<Map<String, Object>> saveDraftParent(@PathVariable Long docId,
                                                            @RequestBody DraftParentEditRequest req) {
        return ApiResponse.ok(lawVersionService.saveOrUpdateDraftParent(
                docId, req.getParentId(), req.getChapterTitle(), req.getArticleNo(), req.getArticleSeq(), req.getFullText()
        ));
    }

    /**
     * 删除草稿态下的单条误切父条文，并自动重算文档条文计数与漏条审计摘要。
     */
    @DeleteMapping("/{docId}/parents/{parentId}")
    public ApiResponse<Map<String, Object>> deleteDraftParent(@PathVariable Long docId,
                                                              @PathVariable String parentId) {
        return ApiResponse.ok(lawVersionService.deleteDraftParent(docId, parentId));
    }

    /**
     * 全异步上传法律文档（支持 TXT/MD/PDF/DOCX/DOC/HTML），20ms 内落库 {@code PARSING} 占位并立即返回，
     * 后台由双隔离线程池全量解析、智能分类路由、父子切分并翻转进入 {@code DRAFT} 草稿审校态。
     */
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

    /**
     * 将处于 {@code DRAFT} 态的法规版本正式发布上线：执行 articleHash 增量 Diff 复用旧向量、
     * 零空窗切换 ES 为 {@code ACTIVE} 并软标旧版本为 {@code DEPRECATED}。
     */
    @PostMapping("/publish/{docId}")
    public ApiResponse<LawPublishResult> publish(@PathVariable Long docId) throws IOException {
        return ApiResponse.ok(lawVersionService.publishVersion(docId));
    }

    /**
     * 删除指定法规版本：未入 ES 的前置态直接清理 MySQL；已发布/废止态需显式传 {@code force=true} 才会连带清理 ES 索引。
     */
    @DeleteMapping("/{docId}")
    public ApiResponse<Map<String, Object>> deleteDoc(@PathVariable Long docId,
                                                      @RequestParam(defaultValue = "false") boolean force) throws IOException {
        return ApiResponse.ok(lawVersionService.deleteLawVersion(docId, force));
    }

    /**
     * 知识库在线混合检索演练接口（返回含意图分流、Self-Query 过滤、各路召回计数与 Rerank 得分的完整 Trace）。
     */
    @GetMapping("/search")
    public ApiResponse<LawSearchTrace> search(
            @RequestParam String query,
            @RequestParam(defaultValue = "5") int topK,
            @RequestParam(defaultValue = "true") boolean rewrite) {
        return ApiResponse.ok(lawHybridSearchService.search(query, List.of(), topK, rewrite));
    }
}
