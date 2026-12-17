package com.lexguard.biz;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.biz.infrastructure.entity.CaseInfoEntity;
import com.lexguard.biz.infrastructure.entity.PersonInfoEntity;
import com.lexguard.biz.infrastructure.mapper.CaseInfoMapper;
import com.lexguard.biz.infrastructure.mapper.ElementDictMapper;
import com.lexguard.biz.infrastructure.mapper.InquestInfoMapper;
import com.lexguard.biz.infrastructure.mapper.PersonInfoMapper;
import com.lexguard.biz.infrastructure.mapper.PrintAuditMapper;
import com.lexguard.biz.service.CaseGraphService;
import com.lexguard.biz.service.InquestBizService;
import com.lexguard.common.security.PoliceContextHolder;
import com.lexguard.common.security.PolicePrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 业务中台核心安全与图谱不变式单元测试（脱离外部 MySQL/Neo4j，纯 Mockito 快速验证）。
 *
 * <p>覆盖的两条底线红线：
 * <ol>
 *   <li><b>ABAC 权限隔离与证件脱敏</b>：跨所基层民警查询他所办案区状态必须被拦截，
 *       市局法制审核员按 {@code orgPath} 前缀放行且返回的身份证号必须脱敏；</li>
 *   <li><b>Neo4j L1/L2 实体主键对齐隔离</b>：无证口供同名人员跨案生成不同主键（防“同名张伟”假团伙），
 *       实名有证人员跨案收敛为同一 MD5 主键（支持串并案且不泄露明文出生日期/证件号）。</li>
 * </ol>
 */
class BizAbacAndGraphTest {

    /** 每条用例执行完毕后强制清理线程上下文，防止静态 ThreadLocal 跨用例污染 */
    @AfterEach
    void tearDown() {
        PoliceContextHolder.clear();
    }

    /**
     * 验证办案区状态查询的实时 ABAC 拦截与放行行为：
     * <ul>
     *   <li>城东所民警 {@code P10086} 访问城西所案件 {@code C002} → 返回 {@code authorized=false}；</li>
     *   <li>市局法制审核员 {@code P90001}（前缀 {@code 3301/}）访问 {@code C002}（路径 {@code 3301/330103}）→
     *       放行并输出脱敏身份证号 {@code 330103********4321}。</li>
     * </ul>
     */
    @Test
    @SuppressWarnings("unchecked")
    void abacShouldBlockCrossUnitOfficerAndAllowCityAuditorWithMaskedId() {
        CaseInfoMapper caseMapper = Mockito.mock(CaseInfoMapper.class);
        PersonInfoMapper personMapper = Mockito.mock(PersonInfoMapper.class);

        // 构造属于城西派出所的测试案件 C002 及其涉案嫌疑人“张伟”（未入区状态=0）
        CaseInfoEntity c002 = new CaseInfoEntity();
        c002.setCaseId("C002");
        c002.setCaseName("城西某小区入室盗窃案");
        c002.setOrgId("ORG_CHENGXI");
        c002.setOrgName("城西派出所");
        c002.setOrgPath("3301/330103");
        c002.setHandlerIds("[\"P20001\"]");
        when(caseMapper.selectById("C002")).thenReturn(c002);

        PersonInfoEntity suspect = new PersonInfoEntity();
        suspect.setPersonId("PER_003");
        suspect.setCaseId("C002");
        suspect.setPersonName("张伟");
        suspect.setIdNo("330103199502024321");
        suspect.setPersonRole("嫌疑人");
        suspect.setInZoneStatus(0);
        when(personMapper.selectList(any())).thenReturn(List.of(suspect));

        InquestBizService service = new InquestBizService(
                Mockito.mock(InquestInfoMapper.class),
                caseMapper,
                personMapper,
                Mockito.mock(ElementDictMapper.class),
                Mockito.mock(PrintAuditMapper.class),
                new ObjectMapper()
        );

        // 场景 1：城东所普通办案民警跨所查询城西所案件，必须被 ABAC 拒绝
        PolicePrincipal chengdongOfficer = new PolicePrincipal(
                "P10086", "张警官", "ORG_CHENGDONG", "城东派出所", "3301/330102",
                List.of(PolicePrincipal.ROLE_HANDLER), null
        );
        PoliceContextHolder.set(chengdongOfficer, "dummy");
        Map<String, Object> denied = service.queryPersonZoneStatusWithAbac("C002");
        assertEquals(Boolean.FALSE, denied.get("authorized"));

        // 场景 2：市局法制审核员按行政前缀 3301/ 跨所审查放行，且身份证号必须掩码脱敏
        PolicePrincipal cityAuditor = new PolicePrincipal(
                "P90001", "王审核员", "ORG_CITY", "市局法制", "3301",
                List.of(PolicePrincipal.ROLE_CITY_AUDITOR), "3301/"
        );
        PoliceContextHolder.set(cityAuditor, "dummy");
        Map<String, Object> allowed = service.queryPersonZoneStatusWithAbac("C002");
        assertEquals(Boolean.TRUE, allowed.get("authorized"));
        List<Map<String, Object>> persons = (List<Map<String, Object>>) allowed.get("persons");
        assertEquals(1, persons.size());
        assertEquals("330103********4321", persons.getFirst().get("maskedIdNo"));
    }

    /**
     * 验证 Neo4j 实体对齐键 {@link CaseGraphService#buildEntityKey} 的 L1/L2 隔离契约：
     * <ul>
     *   <li>L2 无证同名人员（C001 与 C002 的“张伟”）：主键带有 {@code CASE_<caseId>_} 前缀且互不相等，避免假串并；</li>
     *   <li>L1 实名有证人员（相同身份证号跨案）：主键以 {@code ID_} 开头且全局一致，同时不含明文证件片段。</li>
     * </ul>
     */
    @Test
    void graphEntityKeyShouldIsolateSameNameWithoutIdAcrossCases() {
        // L2：无身份证号时按 caseId 强隔离
        String key1 = CaseGraphService.buildEntityKey("C001", "张伟", "PERSON", "");
        String key2 = CaseGraphService.buildEntityKey("C002", "张伟", "PERSON", "");
        assertNotEquals(key1, key2);
        assertTrue(key1.startsWith("CASE_C001_"));

        // L1：有身份证号时跨案唯一合并，且 MD5 哈希中不暴露明文出生日期
        String real1 = CaseGraphService.buildEntityKey("C001", "张伟", "PERSON", "330102199001011234");
        String real2 = CaseGraphService.buildEntityKey("C002", "张伟", "PERSON", "330102199001011234");
        assertEquals(real1, real2);
        assertTrue(real1.startsWith("ID_"));
        assertFalse(real1.contains("19900101"));
    }
}
