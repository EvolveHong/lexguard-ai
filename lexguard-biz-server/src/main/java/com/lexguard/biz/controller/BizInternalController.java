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
 * 业务中台内部微服务 RPC 控制器（路径前缀 {@code /internal/biz}，不向浏览器开放 CORS）。
 *
 * <p>严格按上游调用方划分为两大分组：
 * <ul>
 *   <li><b>8081 Workflow 引擎内部 RPC</b>：获取权威审讯上下文、按元数据拉取六要素字典、拉取启用错别字词表、
 *       执行笔录 ES CQRS 投影与字数增量计算、触发 Neo4j 案件图谱异步重建、写入打印拦截/强制放行审计；</li>
 *   <li><b>8082 纯薄 MCP 网关转发（强制透传民警 JWT + 实时 ABAC 唯一收口）</b>：授权案件目录检索、
 *       涉密笔录 ES 检索、人员关系图谱查询与办案区在区状态核查，确保所有涉密访问均在业务中台统一鉴权。</li>
 * </ul>
 */
@RestController
@RequestMapping("/internal/biz")
@RequiredArgsConstructor
public class BizInternalController {

    private final InquestBizService inquestBizService;
    private final NoteEsService noteEsService;
    private final CaseGraphService caseGraphService;
    private final TypoDictService typoDictService;

    /**
     * 加载审讯场次的权威上下文快照（案件主数据、涉案人信息、原始 HTML 分段及适用六要素清单）。
     *
     * <p>调用方：8081 Workflow 引擎（笔录智能质检/分析流入口第一步，强校验三标识防 AI 盲跑）。
     */
    @GetMapping("/inquests/{inquestId}/context")
    public ApiResponse<BizContractDtos.InquestContextResponse> getInquestContext(@PathVariable String inquestId) {
        return ApiResponse.ok(inquestBizService.loadAuthoritativeContext(inquestId));
    }

    /**
     * 按笔录类型与案由筛选适用的六要素规范字典。
     *
     * <p>调用方：8081 Workflow 引擎（独立查询或复核特定笔录类型/案由的要素要求）。
     */
    @GetMapping("/dict/elements")
    public ApiResponse<List<BizContractDtos.ElementDictDto>> listElements(
            @RequestParam(required = false) String recordType,
            @RequestParam(required = false) String caseReason) {
        return ApiResponse.ok(inquestBizService.loadElementsByMeta(recordType, caseReason));
    }

    /**
     * 拉取全部启用态（{@code enabledFlg=1}）的错别字与语境规范词条。
     *
     * <p>调用方：8081 Workflow 引擎（启动初始化及收到 Redis {@code RTopic} 版本变更事件后拉取全量词表重建 AC 自动机）。
     */
    @GetMapping("/dict/typo/active")
    public ApiResponse<List<BizContractDtos.TypoDictDto>> listActiveTypos() {
        return ApiResponse.ok(typoDictService.listActiveDtos());
    }

    /**
     * 将解析后的笔录问答行 CQRS 投影到 ES {@code lg_note_qa} 索引，并返回当前总字数与相对上次版本的字数变化量。
     *
     * <p>调用方：8081 Workflow 引擎（依据返回的 {@code deltaChars} 判断是否达到增量重跑 LLM 分析阈值）。
     */
    @PostMapping("/notes/project")
    public ApiResponse<BizContractDtos.NoteProjectResponse> projectNote(@RequestBody BizContractDtos.NoteProjectRequest req) {
        return ApiResponse.ok(noteEsService.projectNoteAndComputeDelta(req.getContext(), req.getLines()));
    }

    /**
     * 异步触发指定案件的 Neo4j 关系图谱全量原子重建（基于案件级分布式锁 + 三层实体对齐）。
     *
     * <p>调用方：8081 Workflow 引擎（事实卡片实体关系抽取完成后投递，非阻塞立即返回）。
     */
    @PostMapping("/graph/rebuild")
    public ApiResponse<Void> rebuildGraph(@RequestBody BizContractDtos.GraphRebuildRequest req) {
        caseGraphService.rebuildCaseGraphAsync(req);
        return ApiResponse.ok();
    }

    /**
     * 记录笔录打印门禁拦截或民警强制放行审计留痕至 MySQL {@code lg_print_audit}。
     *
     * <p>调用方：8081 Workflow 引擎（打印前合规校验决策或人工确认强制打印后落库）。
     */
    @PostMapping("/print-audit")
    public ApiResponse<Void> recordPrintAudit(@RequestBody BizContractDtos.PrintAuditRequest req) {
        inquestBizService.recordPrintAudit(req);
        return ApiResponse.ok();
    }

    /**
     * 按当前民警实时 ABAC 权限检索可见案件目录（支持模糊关键词及中文缩略案名解析真实 {@code caseId}）。
     *
     * <p>调用方：8082 MCP 网关透传民警 JWT 调用（对应案件实体解析工具，无权他所案件静默不可见防存在性探测）。
     */
    @GetMapping("/cases/search")
    public ApiResponse<Map<String, Object>> searchCasesAbac(@RequestParam(required = false) String keyword) {
        return ApiResponse.ok(inquestBizService.searchAuthorizedCasesWithAbac(keyword));
    }

    /**
     * 按当前民警实时 ABAC 权限检索 ES 审讯笔录正文（显式 {@code caseId} 强鉴权+Read-Repair；全局检索 Pre-filter 防探测）。
     *
     * <p>调用方：8082 MCP 网关透传民警 JWT 调用（对应笔录内容检索工具）。
     */
    @PostMapping("/notes/search")
    public ApiResponse<Map<String, Object>> searchNotesAbac(@RequestBody BizContractDtos.NoteSearchRequest req) {
        return ApiResponse.ok(noteEsService.searchCaseNotesWithAbac(req.getKeyword(), req.getCaseId()));
    }

    /**
     * 按涉案人姓名查询其 Neo4j 关系图谱（Cypher 层强推当前民警 ABAC 过滤条件，仅返回有权访问的关系边）。
     *
     * <p>调用方：8082 MCP 网关透传民警 JWT 调用（对应人员关系图谱检索工具）。
     */
    @GetMapping("/graph/person")
    public ApiResponse<Map<String, Object>> queryPersonGraphAbac(@RequestParam String personName) {
        return ApiResponse.ok(caseGraphService.queryPersonGraphWithAbac(personName));
    }

    /**
     * 查询指定案件下涉案人员的办案区出入与在区状态（强制实时 ABAC 校验并对身份证号执行脱敏）。
     *
     * <p>调用方：8082 MCP 网关透传民警 JWT 调用（对应办案区状态合规核查工具）。
     */
    @GetMapping("/cases/{caseId}/zone-status")
    public ApiResponse<Map<String, Object>> queryPersonZoneStatusAbac(@PathVariable String caseId) {
        return ApiResponse.ok(inquestBizService.queryPersonZoneStatusWithAbac(caseId));
    }
}
