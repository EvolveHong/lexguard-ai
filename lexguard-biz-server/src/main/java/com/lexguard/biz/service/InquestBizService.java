package com.lexguard.biz.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.biz.infrastructure.entity.CaseInfoEntity;
import com.lexguard.biz.infrastructure.entity.ElementDictEntity;
import com.lexguard.biz.infrastructure.entity.InquestInfoEntity;
import com.lexguard.biz.infrastructure.entity.PersonInfoEntity;
import com.lexguard.biz.infrastructure.entity.PrintAuditEntity;
import com.lexguard.biz.infrastructure.mapper.CaseInfoMapper;
import com.lexguard.biz.infrastructure.mapper.ElementDictMapper;
import com.lexguard.biz.infrastructure.mapper.InquestInfoMapper;
import com.lexguard.biz.infrastructure.mapper.PersonInfoMapper;
import com.lexguard.biz.infrastructure.mapper.PrintAuditMapper;
import com.lexguard.common.api.BizException;
import com.lexguard.common.dto.BizContractDtos;
import com.lexguard.common.model.InquestContext;
import com.lexguard.common.security.PoliceContextHolder;
import com.lexguard.common.security.PolicePrincipal;
import com.lexguard.common.util.NoteHtmlParser;
import com.lexguard.common.util.PiiMaskUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 案件、审讯笔录、人员办案区状态（唯一 ABAC 收口）与打印审计核心领域服务。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class InquestBizService {

    private final InquestInfoMapper inquestMapper;
    private final CaseInfoMapper caseMapper;
    private final PersonInfoMapper personMapper;
    private final ElementDictMapper elementDictMapper;
    private final PrintAuditMapper printAuditMapper;
    private final ObjectMapper objectMapper;

    public List<Map<String, Object>> listInquests() {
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
        return list;
    }

    public Map<String, Object> getInquestDetail(String inquestId) {
        InquestInfoEntity inq = inquestMapper.selectById(inquestId);
        if (inq == null) {
            throw new BizException(404, "未找到审讯记录 " + inquestId);
        }
        CaseInfoEntity ci = caseMapper.selectById(inq.getCaseId());
        PersonInfoEntity pi = personMapper.selectById(inq.getPersonId());
        List<String> segments = parseJsonList(inq.getRawHtmlJson());
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("inquestId", inq.getInquestId());
        res.put("documentId", inq.getDocumentId());
        res.put("caseId", inq.getCaseId());
        res.put("caseInfo", ci);
        res.put("personInfo", pi);
        res.put("recordType", inq.getRecordType());
        res.put("noteSegments", segments);
        res.put("parsedLines", NoteHtmlParser.parseSegments(segments));
        return res;
    }

    public BizContractDtos.InquestContextResponse loadAuthoritativeContext(String inquestId) {
        InquestInfoEntity inq = inquestMapper.selectById(inquestId);
        if (inq == null) {
            throw new BizException(404, "未找到审讯记录 inquestId=" + inquestId);
        }
        CaseInfoEntity ci = caseMapper.selectById(inq.getCaseId());
        PersonInfoEntity pi = personMapper.selectById(inq.getPersonId());
        if (ci == null || pi == null) {
            throw new BizException("核心三标识缺失（case/person 不完整），拒绝盲跑");
        }
        List<String> handlers = parseJsonList(ci.getHandlerIds());
        InquestContext ctx = InquestContext.builder()
                .inquestId(inq.getInquestId())
                .documentId(inq.getDocumentId())
                .caseId(ci.getCaseId())
                .caseNo(ci.getCaseNo())
                .caseName(ci.getCaseName())
                .caseType(ci.getCaseType())
                .caseReason(ci.getCaseReason())
                .recordType(inq.getRecordType())
                .personId(pi.getPersonId())
                .personName(pi.getPersonName())
                .personIdNo(pi.getIdNo())
                .personRole(pi.getPersonRole())
                .inquestNum(inq.getInquestNum() == null ? 1 : inq.getInquestNum())
                .orgId(ci.getOrgId())
                .orgName(ci.getOrgName())
                .orgPath(ci.getOrgPath())
                .handlerIds(handlers)
                .minor(ci.getIsMinor() != null && ci.getIsMinor() == 1)
                .build();

        List<ElementDictEntity> allElements = elementDictMapper.selectList(new LambdaQueryWrapper<ElementDictEntity>()
                .orderByAsc(ElementDictEntity::getSortNo));
        List<BizContractDtos.ElementDictDto> applicable = allElements.stream()
                .filter(e -> e.getRecordType() == null || e.getRecordType().isBlank() || e.getRecordType().equals(ctx.getRecordType()))
                .filter(e -> e.getCaseReason() == null || e.getCaseReason().isBlank() || e.getCaseReason().equals(ctx.getCaseReason()))
                .map(e -> BizContractDtos.ElementDictDto.builder()
                        .elementCode(e.getElementCode())
                        .parentCode(e.getParentCode())
                        .parentName(e.getParentName())
                        .elementName(e.getElementName())
                        .recordType(e.getRecordType())
                        .caseReason(e.getCaseReason())
                        .isRequired(e.getIsRequired())
                        .sortNo(e.getSortNo())
                        .build())
                .toList();

        return BizContractDtos.InquestContextResponse.builder()
                .context(ctx)
                .rawHtmlSegments(parseJsonList(inq.getRawHtmlJson()))
                .applicableElements(applicable)
                .build();
    }

    public List<BizContractDtos.ElementDictDto> loadElementsByMeta(String recordType, String caseReason) {
        List<ElementDictEntity> all = elementDictMapper.selectList(new LambdaQueryWrapper<ElementDictEntity>()
                .orderByAsc(ElementDictEntity::getSortNo));
        return all.stream()
                .filter(e -> e.getRecordType() == null || e.getRecordType().isBlank() || e.getRecordType().equals(recordType))
                .filter(e -> e.getCaseReason() == null || e.getCaseReason().isBlank() || e.getCaseReason().equals(caseReason))
                .map(e -> BizContractDtos.ElementDictDto.builder()
                        .elementCode(e.getElementCode())
                        .parentCode(e.getParentCode())
                        .parentName(e.getParentName())
                        .elementName(e.getElementName())
                        .recordType(e.getRecordType())
                        .caseReason(e.getCaseReason())
                        .isRequired(e.getIsRequired())
                        .sortNo(e.getSortNo())
                        .build())
                .toList();
    }

    /**
     * 供 MCP 网关转发调用的授权案件目录检索（Entity Resolution）：
     * 严格按当前民警实时 ABAC 过滤可见案件，支持按案名/案由/单位/涉案人/编号解析真实 caseId；
     * 无权访问的他所案件在过滤层静默不可见（防存在性探测）。
     */
    public Map<String, Object> searchAuthorizedCasesWithAbac(String keyword) {
        PolicePrincipal principal = requirePrincipal();
        String cleanKeyword = keyword == null ? "" : keyword.trim();
        String userLabel = principal.userName() + "(" + principal.orgName() + ")";
        log.info("[BIZ:searchCases] user={} org={} keyword={}",
                principal.userId(), principal.orgId(), cleanKeyword);

        List<CaseInfoEntity> allCases = caseMapper.selectList(
                new LambdaQueryWrapper<CaseInfoEntity>().orderByAsc(CaseInfoEntity::getCaseId));
        List<Map<String, Object>> matched = new ArrayList<>();

        for (CaseInfoEntity ci : allCases) {
            List<String> handlers = parseJsonList(ci.getHandlerIds());
            if (!principal.canAccessCase(ci.getOrgId(), ci.getOrgPath(), handlers)) {
                continue;
            }
            List<PersonInfoEntity> persons = personMapper.selectList(
                    new LambdaQueryWrapper<PersonInfoEntity>().eq(PersonInfoEntity::getCaseId, ci.getCaseId()));
            List<String> personNames = persons.stream()
                    .map(PersonInfoEntity::getPersonName)
                    .filter(n -> n != null && !n.isBlank())
                    .toList();

            String searchable = String.join(" ",
                    safe(ci.getCaseId()),
                    safe(ci.getCaseNo()),
                    safe(ci.getCaseName()),
                    safe(ci.getCaseType()),
                    safe(ci.getCaseReason()),
                    safe(ci.getOrgName()),
                    String.join(" ", personNames));

            if (cleanKeyword.isEmpty() || matchesCaseKeyword(searchable, cleanKeyword)) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("caseId", ci.getCaseId());
                row.put("caseNo", safe(ci.getCaseNo()));
                row.put("caseName", safe(ci.getCaseName()));
                row.put("caseType", safe(ci.getCaseType()));
                row.put("caseReason", safe(ci.getCaseReason()));
                row.put("orgName", safe(ci.getOrgName()));
                row.put("persons", personNames);
                matched.add(row);
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("authorizedUser", userLabel);
        out.put("scopeNote", "已按当前权限范围过滤（" + principal.orgName() + "）");
        out.put("totalHits", matched.size());
        out.put("cases", matched);
        return out;
    }

    /**
     * 通用文本检索匹配（零业务词表硬编码）：
     * 1) 空白分词后全词子串命中，或整体直接子串命中；
     * 2) 针对中文缩略案名（如“城西盗窃案”匹配“王某城西小区盗窃电动车案”），按通用字符 2-gram 重合度判定（需至少命中 2 个不重叠二元组且覆盖率 >= 40%）。
     */
    static boolean matchesCaseKeyword(String searchableText, String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return true;
        }
        if (searchableText == null || searchableText.isBlank()) {
            return false;
        }
        String normText = searchableText.toLowerCase();
        String normKw = keyword.trim().toLowerCase();
        if (normText.contains(normKw)) {
            return true;
        }
        String[] spaceTokens = normKw.split("\\s+");
        if (spaceTokens.length > 1) {
            boolean allHit = true;
            for (String tok : spaceTokens) {
                if (!tok.isEmpty() && !normText.contains(tok)) {
                    allHit = false;
                    break;
                }
            }
            if (allHit) {
                return true;
            }
        }
        String compactKw = normKw.replaceAll("[\\s《》“”\"'()（）·、,，。:：]", "");
        if (compactKw.length() < 4) {
            return normText.contains(compactKw);
        }
        String compactText = normText.replaceAll("\\s+", "");
        int totalBigrams = compactKw.length() - 1;
        int matchedBigrams = 0;
        for (int i = 0; i < totalBigrams; i++) {
            String bg = compactKw.substring(i, i + 2);
            if (compactText.contains(bg)) {
                matchedBigrams++;
            }
        }
        return matchedBigrams >= 2 && (double) matchedBigrams / totalBigrams >= 0.40;
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    /**
     * 供 MCP 网关转发调用的办案区状态查询：唯一收口 ABAC 数据权限校验与身份证号脱敏。
     */
    public Map<String, Object> queryPersonZoneStatusWithAbac(String caseId) {
        PolicePrincipal principal = requirePrincipal();
        log.info("[BIZ:queryPersonZoneStatus] user={} org={} caseId={}",
                principal.userId(), principal.orgId(), caseId);

        CaseInfoEntity caseInfo = caseMapper.selectById(caseId);
        if (caseInfo == null) {
            return Map.of("found", false, "message", "未找到案件 " + caseId);
        }

        List<String> handlers = parseJsonList(caseInfo.getHandlerIds());
        if (!principal.canAccessCase(caseInfo.getOrgId(), caseInfo.getOrgPath(), handlers)) {
            log.warn("[ABAC_DENIED] user={} tried to access case={} owned by {}",
                    principal.userId(), caseId, caseInfo.getOrgId());
            return Map.of(
                    "authorized", false,
                    "message", "无权访问案件 " + caseId + "（ABAC 权限拦截：非本办案单位主办/协办民警或上级审核员）"
            );
        }

        List<PersonInfoEntity> persons = personMapper.selectList(new LambdaQueryWrapper<PersonInfoEntity>()
                .eq(PersonInfoEntity::getCaseId, caseId));
        List<Map<String, Object>> list = new ArrayList<>();
        for (PersonInfoEntity p : persons) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("personId", p.getPersonId());
            row.put("personName", p.getPersonName());
            row.put("maskedIdNo", PiiMaskUtil.maskIdNo(p.getIdNo()));
            row.put("personRole", p.getPersonRole());
            row.put("inZoneStatus", p.getInZoneStatus());
            row.put("inZoneStatusLabel", switch (p.getInZoneStatus() == null ? 0 : p.getInZoneStatus()) {
                case 1 -> "在办案区";
                case 2 -> "已出区";
                default -> "未入区（风险告警）";
            });
            row.put("entryTime", p.getEntryTime() == null ? "" : p.getEntryTime().toString());
            row.put("exitTime", p.getExitTime() == null ? "" : p.getExitTime().toString());
            list.add(row);
        }
        return Map.of(
                "authorized", true,
                "caseId", caseInfo.getCaseId(),
                "caseName", caseInfo.getCaseName(),
                "orgName", caseInfo.getOrgName(),
                "persons", list
        );
    }

    public void recordPrintAudit(BizContractDtos.PrintAuditRequest req) {
        PrintAuditEntity audit = new PrintAuditEntity();
        audit.setDocumentId(req.getDocumentId());
        audit.setCaseId(req.getCaseId());
        audit.setOperatorId(req.getOperatorId() == null ? "UNKNOWN" : req.getOperatorId());
        audit.setBlockReason(req.getBlockReason());
        audit.setForceFlag(req.getForceFlag());
        audit.setForceRemark(req.getForceRemark());
        printAuditMapper.insert(audit);
    }

    private PolicePrincipal requirePrincipal() {
        PolicePrincipal principal = PoliceContextHolder.getPrincipal();
        if (principal == null) {
            throw new SecurityException("未携带有效民警 JWT 身份凭证，拒绝访问涉密业务数据");
        }
        return principal;
    }

    private List<String> parseJsonList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<>() {
            });
        } catch (Exception e) {
            return List.of();
        }
    }
}
