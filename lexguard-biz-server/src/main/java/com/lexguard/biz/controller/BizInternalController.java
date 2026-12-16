package com.lexguard.biz.controller;

import com.lexguard.biz.service.CaseGraphService;
import com.lexguard.biz.service.InquestBizService;
import com.lexguard.biz.service.NoteEsService;
import com.lexguard.biz.service.TypoDictService;
import com.lexguard.common.api.ApiResponse;
import com.lexguard.common.dto.BizContractDtos;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 内部微服务 RPC 接口（严格区分调用方）：
 * - 供 8081 Workflow 引擎：权威上下文、词典拉取、笔录 ES 投影、Neo4j 图谱重建、打印审计落库；
 * - 供 8082 纯薄 MCP 网关（透传 JWT + 强控 ABAC）：笔录检索、人员关系图谱查询、办案区状态核查。
 */
@RestController
@RequestMapping("/internal/biz")
@RequiredArgsConstructor
public class BizInternalController {

    private final InquestBizService inquestBizService;
    private final NoteEsService noteEsService;
    private final CaseGraphService caseGraphService;
    private final TypoDictService typoDictService;

    @GetMapping("/inquests/{inquestId}/context")
    public ApiResponse<BizContractDtos.InquestContextResponse> getInquestContext(@PathVariable String inquestId) {
        return ApiResponse.ok(inquestBizService.loadAuthoritativeContext(inquestId));
    }

    @GetMapping("/dict/elements")
    public ApiResponse<List<BizContractDtos.ElementDictDto>> listElements(
            @RequestParam(required = false) String recordType,
            @RequestParam(required = false) String caseReason) {
        return ApiResponse.ok(inquestBizService.loadElementsByMeta(recordType, caseReason));
    }

    @GetMapping("/dict/typo/active")
    public ApiResponse<List<BizContractDtos.TypoDictDto>> listActiveTypos() {
        return ApiResponse.ok(typoDictService.listActiveDtos());
    }

    @PostMapping("/notes/project")
    public ApiResponse<BizContractDtos.NoteProjectResponse> projectNote(@RequestBody BizContractDtos.NoteProjectRequest req) {
        return ApiResponse.ok(noteEsService.projectNoteAndComputeDelta(req.getContext(), req.getLines()));
    }

    @PostMapping("/graph/rebuild")
    public ApiResponse<Void> rebuildGraph(@RequestBody BizContractDtos.GraphRebuildRequest req) {
        caseGraphService.rebuildCaseGraphAsync(req);
        return ApiResponse.ok();
    }

    @PostMapping("/print-audit")
    public ApiResponse<Void> recordPrintAudit(@RequestBody BizContractDtos.PrintAuditRequest req) {
        inquestBizService.recordPrintAudit(req);
        return ApiResponse.ok();
    }

    @GetMapping("/cases/search")
    public ApiResponse<Map<String, Object>> searchCasesAbac(@RequestParam(required = false) String keyword) {
        return ApiResponse.ok(inquestBizService.searchAuthorizedCasesWithAbac(keyword));
    }

    @PostMapping("/notes/search")
    public ApiResponse<Map<String, Object>> searchNotesAbac(@RequestBody BizContractDtos.NoteSearchRequest req) {
        return ApiResponse.ok(noteEsService.searchCaseNotesWithAbac(req.getKeyword(), req.getCaseId()));
    }

    @GetMapping("/graph/person")
    public ApiResponse<Map<String, Object>> queryPersonGraphAbac(@RequestParam String personName) {
        return ApiResponse.ok(caseGraphService.queryPersonGraphWithAbac(personName));
    }

    @GetMapping("/cases/{caseId}/zone-status")
    public ApiResponse<Map<String, Object>> queryPersonZoneStatusAbac(@PathVariable String caseId) {
        return ApiResponse.ok(inquestBizService.queryPersonZoneStatusWithAbac(caseId));
    }
}
