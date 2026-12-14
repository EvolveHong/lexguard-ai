package com.lexguard.server.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.common.api.ApiResponse;
import com.lexguard.common.api.BizException;
import com.lexguard.common.entity.CaseInfoEntity;
import com.lexguard.common.entity.InquestInfoEntity;
import com.lexguard.common.entity.PersonInfoEntity;
import com.lexguard.common.prompt.PromptTemplateProvider;
import com.lexguard.common.security.JwtTokenProvider;
import com.lexguard.common.security.PoliceContextHolder;
import com.lexguard.common.security.PolicePrincipal;
import com.lexguard.common.util.NoteHtmlParser;
import com.lexguard.server.mapper.CaseInfoMapper;
import com.lexguard.server.mapper.InquestInfoMapper;
import com.lexguard.server.mapper.PersonInfoMapper;
import com.lexguard.server.service.GpuQuotaDebounceService;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模拟警员 JWT 登录（一键切换 3 个角色验证 ABAC）+ 审讯案件列表 + 系统状态查询。
 */
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class AuthAndInquestController {

    private final JwtTokenProvider jwtTokenProvider;
    private final InquestInfoMapper inquestMapper;
    private final CaseInfoMapper caseMapper;
    private final PersonInfoMapper personMapper;
    private final GpuQuotaDebounceService quotaDebounceService;
    private final PromptTemplateProvider promptManager;
    private final ObjectMapper objectMapper;

    @Data
    public static class MockLoginRequest {
        private String roleKey;
    }

    @PostMapping("/auth/mock-login")
    public ApiResponse<Map<String, Object>> mockLogin(@RequestBody MockLoginRequest req) {
        String key = req == null || req.getRoleKey() == null ? "P10086" : req.getRoleKey();
        PolicePrincipal principal = switch (key) {
            case "P20001" -> new PolicePrincipal(
                    "P20001", "李警官（城西所）", "ORG_CHENGXI", "城西派出所", "3301/330103",
                    List.of(PolicePrincipal.ROLE_HANDLER), null
            );
            case "P90001" -> new PolicePrincipal(
                    "P90001", "王审核员（市局法制）", "ORG_CITY", "杭州市公安局法制支队", "3301",
                    List.of(PolicePrincipal.ROLE_CITY_AUDITOR), "3301/"
            );
            default -> new PolicePrincipal(
                    "P10086", "张警官（城东所）", "ORG_CHENGDONG", "城东派出所", "3301/330102",
                    List.of(PolicePrincipal.ROLE_HANDLER), null
            );
        };
        String token = jwtTokenProvider.createToken(principal);
        return ApiResponse.ok(Map.of("token", token, "principal", principal));
    }

    @GetMapping("/inquest/list")
    public ApiResponse<List<Map<String, Object>>> listInquests() {
        List<InquestInfoEntity> inquests = inquestMapper.selectList(new LambdaQueryWrapper<InquestInfoEntity>()
                .orderByAsc(InquestInfoEntity::getInquestId));
        List<Map<String, Object>> list = new ArrayList<>();
        for (InquestInfoEntity inq : inquests) {
            CaseInfoEntity ci = caseMapper.selectById(inq.getCaseId());
            PersonInfoEntity pi = personMapper.selectById(inq.getPersonId());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("inquestId", inq.getInquestId());
            row.put("documentId", inq.getDocumentId());
            row.put("caseId", inq.getCaseId());
            row.put("caseName", ci == null ? "" : ci.getCaseName());
            row.put("caseType", ci == null ? "" : ci.getCaseType());
            row.put("caseReason", ci == null ? "" : ci.getCaseReason());
            row.put("orgName", ci == null ? "" : ci.getOrgName());
            row.put("recordType", inq.getRecordType());
            row.put("personName", pi == null ? "" : pi.getPersonName());
            row.put("personRole", pi == null ? "" : pi.getPersonRole());
            list.add(row);
        }
        return ApiResponse.ok(list);
    }

    @GetMapping("/inquest/{inquestId}")
    public ApiResponse<Map<String, Object>> getInquest(@PathVariable String inquestId) {
        InquestInfoEntity inq = inquestMapper.selectById(inquestId);
        if (inq == null) {
            throw new BizException(404, "未找到审讯记录 " + inquestId);
        }
        CaseInfoEntity ci = caseMapper.selectById(inq.getCaseId());
        PersonInfoEntity pi = personMapper.selectById(inq.getPersonId());
        List<String> segments;
        try {
            segments = objectMapper.readValue(inq.getRawHtmlJson(), new TypeReference<>() {
            });
        } catch (Exception e) {
            segments = List.of();
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("inquestId", inq.getInquestId());
        res.put("documentId", inq.getDocumentId());
        res.put("caseId", inq.getCaseId());
        res.put("caseInfo", ci);
        res.put("personInfo", pi);
        res.put("recordType", inq.getRecordType());
        res.put("noteSegments", segments);
        res.put("parsedLines", NoteHtmlParser.parseSegments(segments));
        return ApiResponse.ok(res);
    }

    @GetMapping("/system/status")
    public ApiResponse<Map<String, Object>> systemStatus() {
        return ApiResponse.ok(Map.of(
                "currentUser", PoliceContextHolder.getPrincipal() == null ? Map.of() : PoliceContextHolder.getPrincipal(),
                "quotas", quotaDebounceService.quotaSnapshot(),
                "promptVersions", promptManager.snapshotVersions()
        ));
    }
}
