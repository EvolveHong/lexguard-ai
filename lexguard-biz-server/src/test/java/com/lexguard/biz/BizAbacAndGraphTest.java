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

class BizAbacAndGraphTest {

    @AfterEach
    void tearDown() {
        PoliceContextHolder.clear();
    }

    @Test
    @SuppressWarnings("unchecked")
    void abacShouldBlockCrossUnitOfficerAndAllowCityAuditorWithMaskedId() {
        CaseInfoMapper caseMapper = Mockito.mock(CaseInfoMapper.class);
        PersonInfoMapper personMapper = Mockito.mock(PersonInfoMapper.class);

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

        PolicePrincipal chengdongOfficer = new PolicePrincipal(
                "P10086", "张警官", "ORG_CHENGDONG", "城东派出所", "3301/330102",
                List.of(PolicePrincipal.ROLE_HANDLER), null
        );
        PoliceContextHolder.set(chengdongOfficer, "dummy");
        Map<String, Object> denied = service.queryPersonZoneStatusWithAbac("C002");
        assertEquals(Boolean.FALSE, denied.get("authorized"));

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

    @Test
    void graphEntityKeyShouldIsolateSameNameWithoutIdAcrossCases() {
        String key1 = CaseGraphService.buildEntityKey("C001", "张伟", "PERSON", "");
        String key2 = CaseGraphService.buildEntityKey("C002", "张伟", "PERSON", "");
        assertNotEquals(key1, key2);
        assertTrue(key1.startsWith("CASE_C001_"));

        String real1 = CaseGraphService.buildEntityKey("C001", "张伟", "PERSON", "330102199001011234");
        String real2 = CaseGraphService.buildEntityKey("C002", "张伟", "PERSON", "330102199001011234");
        assertEquals(real1, real2);
        assertTrue(real1.startsWith("ID_"));
        assertFalse(real1.contains("19900101"));
    }
}
