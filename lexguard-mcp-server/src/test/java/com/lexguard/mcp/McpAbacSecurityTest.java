package com.lexguard.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.common.entity.CaseInfoEntity;
import com.lexguard.common.entity.PersonInfoEntity;
import com.lexguard.common.security.PoliceContextHolder;
import com.lexguard.common.security.PolicePrincipal;
import com.lexguard.mcp.mapper.McpCaseMapper;
import com.lexguard.mcp.mapper.McpPersonMapper;
import com.lexguard.mcp.tool.PoliceMcpTools;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

class McpAbacSecurityTest {

    @AfterEach
    void tearDown() {
        PoliceContextHolder.clear();
    }

    @Test
    void shouldRejectUnauthenticatedAndCrossOrgAccessAndAllowCityAuditorWithMaskedPii() {
        McpCaseMapper caseMapper = Mockito.mock(McpCaseMapper.class);
        McpPersonMapper personMapper = Mockito.mock(McpPersonMapper.class);

        CaseInfoEntity c002 = new CaseInfoEntity();
        c002.setCaseId("C002");
        c002.setCaseName("王某城西小区盗窃电动车案");
        c002.setOrgId("ORG_CHENGXI");
        c002.setOrgName("城西派出所");
        c002.setOrgPath("3301/330103");
        c002.setHandlerIds("[\"P20001\"]");

        PersonInfoEntity p003 = new PersonInfoEntity();
        p003.setPersonId("PER_003");
        p003.setCaseId("C002");
        p003.setPersonName("王某");
        p003.setIdNo("330103198811114321");
        p003.setPersonRole("嫌疑人");
        p003.setInZoneStatus(1);

        when(caseMapper.selectById("C002")).thenReturn(c002);
        when(personMapper.selectList(any())).thenReturn(List.of(p003));

        PoliceMcpTools tools = new PoliceMcpTools(null, null, null, caseMapper, personMapper, new ObjectMapper());

        // 1. 未认证拒绝
        assertThatThrownBy(() -> tools.queryPersonZoneStatus("C002"))
                .isInstanceOf(SecurityException.class);

        // 2. 城东民警越权查城西案件 C002 -> ABAC 拦截
        PoliceContextHolder.set(new PolicePrincipal(
                "P10086", "张警官", "ORG_CHENGDONG", "城东派出所", "3301/330102",
                List.of(PolicePrincipal.ROLE_HANDLER), null
        ), "jwt");
        Map<String, Object> denied = tools.queryPersonZoneStatus("C002");
        assertThat(denied.get("authorized")).isEqualTo(false);

        // 3. 市局法制审核员按 orgPath 前缀放行，且身份证号脱敏
        PoliceContextHolder.set(new PolicePrincipal(
                "P90001", "市局法制审核员", "ORG_CITY", "杭州市公安局", "3301",
                List.of(PolicePrincipal.ROLE_CITY_AUDITOR), "3301/"
        ), "jwt");
        Map<String, Object> allowed = tools.queryPersonZoneStatus("C002");
        assertThat(allowed.get("authorized")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> persons = (List<Map<String, Object>>) allowed.get("persons");
        assertThat(persons).hasSize(1);
        assertThat(persons.getFirst().get("maskedIdNo")).isEqualTo("330103********4321");
    }
}
