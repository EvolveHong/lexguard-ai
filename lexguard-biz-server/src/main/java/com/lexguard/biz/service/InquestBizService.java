package com.lexguard.biz.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.biz.event.InquestEventPublisher;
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
import com.lexguard.common.event.InquestSavedEvent;
import com.lexguard.common.model.InquestContext;
import com.lexguard.common.model.NoteQaVo;
import com.lexguard.common.security.PoliceContextHolder;
import com.lexguard.common.security.PolicePrincipal;
import com.lexguard.common.util.NoteHtmlParser;
import com.lexguard.common.util.PiiMaskUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 案件主数据、审讯笔录上下文、六要素规范字典、办案区状态核查（ABAC 唯一收口）与打印审计核心领域服务。
 *
 * <p>上下游调用方与职责划分：
 * <ul>
 *   <li><b>前端笔录工作台（{@code InquestController}）</b>：拉取审讯摘要列表与单场审讯结构化问答详情；</li>
 *   <li><b>AI 编排服务（{@code BizInternalController}）</b>：装配强校验三标识的权威审讯上下文、
 *       按笔录类型/案由过滤六要素字典、持久化打印拦截/强制放行审计流水；</li>
 *   <li><b>MCP 网关（透传民警 JWT）</b>：执行授权案件目录实体解析（防存在性探测）及实时 ABAC 办案区状态核查（证件脱敏）。</li>
 * </ul>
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
    private final NoteEsService noteEsService;
    private final InquestEventPublisher inquestEventPublisher;
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper objectMapper;

    /**
     * 查询全部审讯场次摘要列表（聚合所属案件及被讯问/询问人基础信息），供前端左侧笔录列表渲染。
     * <p>若当前线程携带民警身份，附带 {@code authorized} 标记供前端区分本所可办案件与跨所 ABAC 测试案件，但不返回任何正文内容。
     */
    public List<Map<String, Object>> listInquests() {
        PolicePrincipal principal = PoliceContextHolder.getPrincipal();
        List<InquestInfoEntity> inquests = inquestMapper.selectList(new LambdaQueryWrapper<InquestInfoEntity>()
                .orderByAsc(InquestInfoEntity::getInquestId));
        List<Map<String, Object>> list = new ArrayList<>();
        for (InquestInfoEntity inq : inquests) {
            CaseInfoEntity ci = caseMapper.selectById(inq.getCaseId());
            PersonInfoEntity pi = personMapper.selectById(inq.getPersonId());
            boolean authorized = principal != null && ci != null
                    && principal.canAccessCase(ci.getOrgId(), ci.getOrgPath(), parseJsonList(ci.getHandlerIds()));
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
            row.put("authorized", authorized);
            list.add(row);
        }
        return list;
    }

    /**
     * 查询单场审讯完整详情（案件、涉案人、原始 HTML 分段及经 {@link NoteHtmlParser} 解析后的结构化问答行），
     * 供前端笔录工作台展示；强制执行实时 ABAC 读权限校验，严防跨所越权窥视审讯笔录原文。
     */
    public Map<String, Object> getInquestDetail(String inquestId) {
        PolicePrincipal principal = requirePrincipal();
        InquestInfoEntity inq = inquestMapper.selectById(inquestId);
        if (inq == null) {
            throw new BizException(404, "未找到审讯记录 " + inquestId);
        }
        CaseInfoEntity ci = caseMapper.selectById(inq.getCaseId());
        if (ci == null) {
            throw new BizException(404, "未找到审讯关联案件 " + inq.getCaseId());
        }
        List<String> handlers = parseJsonList(ci.getHandlerIds());
        if (!principal.canAccessCase(ci.getOrgId(), ci.getOrgPath(), handlers)) {
            log.warn("[ABAC_DENIED] user={} tried to read inquest={} of case={} owned by {}",
                    principal.userId(), inquestId, ci.getCaseId(), ci.getOrgId());
            throw new BizException(403, "无权查看案件 " + ci.getCaseId() + " 的审讯笔录（ABAC 权限拦截：非本案承办民警或上级审核员）");
        }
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

    /**
     * 审讯笔录权威保存主流程（归属基础业务中台写操作，严格 ABAC + 事务提交后本地 CQRS 投影 + 领域事件异步驱动 AI）：
     * <ol>
     *   <li><b>实时 ABAC 写权限校验</b>：确认当前登录民警有权操作该笔录所属案件，严防跨所越权篡改；</li>
     *   <li><b>编程式短事务落库 MySQL</b>：经 {@link TransactionTemplate} 更新 {@code lg_inquest_info.raw_html_json}
     *       （若 {@code triggerType == 3} 同步记录审讯结束时间 {@code end_time}），避免在事务内调用 ES/Redis 长时间占死数据库连接；</li>
     *   <li><b>事务提交后本地 CQRS 投影</b>：由业务中台直接投影至 ES {@code lg_note_qa} 并计算权威 {@code totalChars / deltaChars}，
     *       保障 MySQL 与 ES 读模型天然一致且零 AI 依赖；</li>
     *   <li><b>事件驱动解耦触发 AI</b>：投递 {@link InquestSavedEvent} 至持久化事件流（Redis Streams / RocketMQ SPI），
     *       由 ai-server 消费者组异步竞争消费；即便 AI 服务宕机或事件通道抖动，核心笔录保存依然 100% 成功不受阻断。</li>
     * </ol>
     */
    public BizContractDtos.InquestSaveResponse saveInquestNote(String inquestId,
                                                               BizContractDtos.InquestSaveRequest req) {
        PolicePrincipal principal = requirePrincipal();
        if (req == null || req.getNoteSegments() == null || req.getNoteSegments().isEmpty()) {
            throw new BizException(400, "笔录内容不能为空，请至少保留一条有效问答段落");
        }

        // 1. 加载三标识并执行实时 ABAC 写权限校验，拒绝跨所或非承办人越权修改笔录
        InquestInfoEntity inq = inquestMapper.selectById(inquestId);
        if (inq == null) {
            throw new BizException(404, "未找到审讯记录 " + inquestId);
        }
        CaseInfoEntity ci = caseMapper.selectById(inq.getCaseId());
        PersonInfoEntity pi = personMapper.selectById(inq.getPersonId());
        if (ci == null || pi == null) {
            throw new BizException(500, "案件或涉案人核心三标识缺失，无法保存笔录");
        }
        List<String> handlers = parseJsonList(ci.getHandlerIds());
        if (!principal.canAccessCase(ci.getOrgId(), ci.getOrgPath(), handlers)) {
            log.warn("[ABAC_DENIED] user={} tried to save inquest={} of case={} owned by {}",
                    principal.userId(), inquestId, ci.getCaseId(), ci.getOrgId());
            throw new BizException(403, "无权修改案件 " + ci.getCaseId() + " 的审讯笔录（ABAC 权限拦截：非本案承办民警或上级审核员）");
        }

        // 2. 统一由后端权威清洗校验，防止空壳 HTML 落库
        List<NoteQaVo> parsedLines = NoteHtmlParser.parseSegments(req.getNoteSegments());
        if (parsedLines.isEmpty()) {
            throw new BizException(400, "笔录清洗后无有效正文内容，请检查输入段落");
        }

        String rawHtmlJson;
        try {
            rawHtmlJson = objectMapper.writeValueAsString(req.getNoteSegments());
        } catch (Exception e) {
            throw new BizException(500, "笔录 JSON 序列化失败: " + e.getMessage());
        }

        // triggerType: 0=静默保存（仅落盘 MySQL + ES 投影，不触发新一轮 AI 分析），1=自动保存，2=手动全量分析，3=结束审讯并保存
        int triggerType = (req.getTriggerType() >= 0 && req.getTriggerType() <= 3) ? req.getTriggerType() : 1;
        LocalDateTime now = LocalDateTime.now();

        // 3. 编程式短事务落盘 MySQL：事务提交后再做 ES 投影与事件发布，绝不让下游消费读到未提交脏状态
        transactionTemplate.executeWithoutResult(status -> {
            inq.setRawHtmlJson(rawHtmlJson);
            inq.setUpdateTime(now);
            if (triggerType == 3 && inq.getEndTime() == null) {
                inq.setEndTime(now);
            }
            inquestMapper.updateById(inq);
        });

        // 4. 事务已提交：本地完成 ES lg_note_qa 投影并计算唯一权威的 totalChars / deltaChars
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
        BizContractDtos.NoteProjectResponse proj = noteEsService.projectNoteAndComputeDelta(ctx, parsedLines);
        int totalChars = proj.getTotalChars();
        int deltaChars = proj.getDeltaChars();

        // 5. triggerType >= 1 时把「笔录已保存」事件写入 Redis Stream，由 ai-server 的 InquestSavedEventConsumer 消费并触发四层分析；
        //    triggerType == 0 仅静默落盘不重算（避免采纳单条纠错时冲刷当前分析面板）
        String eventId = "";
        boolean published = false;
        if (triggerType >= 1) {
            eventId = "EVT_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
            InquestSavedEvent event = InquestSavedEvent.builder()
                    .eventId(eventId)
                    .inquestId(inq.getInquestId())
                    .documentId(inq.getDocumentId())
                    .caseId(ci.getCaseId())
                    .triggerType(triggerType)
                    .totalChars(totalChars)
                    .deltaChars(deltaChars)
                    .saveTimestamp(System.currentTimeMillis())
                    .operatorId(principal.userId())
                    .clientId(req.getClientId())
                    .build();
            published = inquestEventPublisher.publishInquestSaved(event);
        }

        log.info("[BIZ:saveInquest] saved inquestId={} docId={} user={} trigger={} totalChars={} deltaChars={} eventId={} published={}",
                inquestId, inq.getDocumentId(), principal.userId(), triggerType, totalChars, deltaChars, eventId, published);

        return BizContractDtos.InquestSaveResponse.builder()
                .inquestId(inq.getInquestId())
                .documentId(inq.getDocumentId())
                .caseId(ci.getCaseId())
                .saved(true)
                .eventPublished(published)
                .eventId(eventId)
                .totalChars(totalChars)
                .deltaChars(deltaChars)
                .updateTime(now.toString())
                .parsedLines(parsedLines)
                .build();
    }

    /**
     * 供 AI 编排服务调用的权威审讯上下文装配接口：
     * <ol>
     *   <li><b>核心三标识强校验</b>：必须同时存在审讯记录、案件主数据、涉案人档案，否则直接阻断拒绝 AI 盲跑；</li>
     *   <li><b>上下文快照构建</b>：组装包含组织路径、办案人列表、未成年人标识等权限与合规字段的 {@link InquestContext}；</li>
     *   <li><b>六要素动态过滤</b>：按当前笔录类型（{@code recordType}）与案由（{@code caseReason}）筛选适用要素清单
     *       （字典中两字段为空串/null 视为全类型/全案由通用通配）。</li>
     * </ol>
     */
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

        // 按 sortNo 升序读取全量六要素字典，并按笔录类型与案由做双维度过滤（字典字段为空表示通配适用）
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

    /**
     * 按指定的笔录类型与案由独立查询适用的六要素字典（字典项对应字段为空串/null 时视为通用要素命中），
     * 供 AI 编排服务按元数据动态拉取质检维度。
     */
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
     * 供 MCP 网关透传 JWT 调用的授权案件目录检索（Entity Resolution）：
     * <ul>
     *   <li><b>实时 ABAC 先置过滤</b>：逐案校验 {@code principal.canAccessCase(orgId, orgPath, handlers)}，
     *       无权访问的他所案件在过滤层静默跳过，绝不返回“存在但无权”提示，严格贯彻防存在性探测；</li>
     *   <li><b>多字段拼接匹配</b>：将案件 ID、受立案号、案名、案件性质、案由、办案单位与全部涉案人姓名拼装为待检索串，
     *       交由 {@link #matchesCaseKeyword} 完成通用关键词/中文缩略案名解析，帮助大模型准确反查真实 {@code caseId}。</li>
     * </ul>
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
            // 先置 ABAC 静默过滤：无权他所案件不参与匹配也不暴露任何存在痕迹
            if (!principal.canAccessCase(ci.getOrgId(), ci.getOrgPath(), handlers)) {
                continue;
            }
            List<PersonInfoEntity> persons = personMapper.selectList(
                    new LambdaQueryWrapper<PersonInfoEntity>().eq(PersonInfoEntity::getCaseId, ci.getCaseId()));
            List<String> personNames = persons.stream()
                    .map(PersonInfoEntity::getPersonName)
                    .filter(n -> n != null && !n.isBlank())
                    .toList();

            // 汇总案件全维度检索文本，兼容按编号、案名、案由、派出所或涉案人姓名反查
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
     * 通用文本检索匹配算法（零业务词表硬编码，三级降级策略）：
     * <ol>
     *   <li><b>整体子串直配</b>：忽略大小写直接判定是否包含完整关键词；</li>
     *   <li><b>空白多词全命中</b>：若关键词含空格拆分后的多个词项（如“盗窃 电动车”），全部命中即通过；</li>
     *   <li><b>中文缩略案名通用 2-gram 重合度匹配</b>：去除常见中英文标点与空白后，长度不足 4 字退回子串匹配；
     *       4 字及以上按滑动字符 2-gram 切分（例如“城西盗窃案”切为“城西/西盗/盗窃/窃案”去匹配“王某城西小区盗窃电动车案”），
     *       要求至少命中 2 个二元组且二元组覆盖率 ≥ 40%，兼顾高召回与防跨案误命中。</li>
     * </ol>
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
        // 策略 1：完整关键词直接子串命中
        if (normText.contains(normKw)) {
            return true;
        }
        // 策略 2：空白分隔多关键词全部命中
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
        // 策略 3：去标点后针对 4 字及以上的缩略案名计算滑动 2-gram 覆盖率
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

    /** 空值安全转空串，防止拼接检索文本或返回 Map 时出现 null 异常 */
    private static String safe(String s) {
        return s == null ? "" : s;
    }

    /**
     * 供 MCP 网关透传 JWT 调用的涉案人员办案区在区状态合规核查（唯一 ABAC 收口）：
     * <ol>
     *   <li>直查 MySQL {@code lg_case_info} 做实时 ABAC 权限校验，越权访问明确返回 {@code authorized=false} 并记录拦截审计日志；</li>
     *   <li>校验通过后查询案件关联涉案人列表，身份证号强制经 {@link PiiMaskUtil#maskIdNo} 脱敏输出；</li>
     *   <li>将 {@code inZoneStatus} 数值映射为可读中文状态标签（0=未入区风险告警 / 1=在办案区 / 2=已出区）。</li>
     * </ol>
     */
    public Map<String, Object> queryPersonZoneStatusWithAbac(String caseId) {
        PolicePrincipal principal = requirePrincipal();
        log.info("[BIZ:queryPersonZoneStatus] user={} org={} caseId={}",
                principal.userId(), principal.orgId(), caseId);

        CaseInfoEntity caseInfo = caseMapper.selectById(caseId);
        if (caseInfo == null) {
            return Map.of("found", false, "message", "未找到案件 " + caseId);
        }

        // 实时 ABAC 校验：基层民警须匹配办案单位且在 handlerIds 内；市局法制审核员须匹配 orgPath 前缀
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
            // 严禁明文外泄，所有对外返回均输出脱敏身份证号（前6后4中间掩码）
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

    /**
     * 将 AI 编排服务上报的打印拦截或民警强制放行审计事件落库 MySQL {@code lg_print_audit} 表。
     */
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

    /**
     * 强制提取当前请求线程中的已验签民警身份主体；缺失时抛出 {@link SecurityException}（由全局异常处理器返回 401）。
     */
    private PolicePrincipal requirePrincipal() {
        PolicePrincipal principal = PoliceContextHolder.getPrincipal();
        if (principal == null) {
            throw new SecurityException("未携带有效民警 JWT 身份凭证，拒绝访问涉密业务数据");
        }
        return principal;
    }

    /**
     * 安全反序列化 JSON 字符串数组（用于解析 {@code handlerIds} 与 {@code rawHtmlJson}），格式异常时降级返回空列表。
     */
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
