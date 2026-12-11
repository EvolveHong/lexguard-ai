package com.lexguard.common.security;

import java.util.List;

/**
 * 民警身份主体（由 JWT 验签解析，绝不由大模型入参决定）。
 * 用于 MySQL / ES / Neo4j 全链路 ABAC 数据权限前置下推。
 */
public record PolicePrincipal(
        String userId,
        String userName,
        String orgId,
        String orgName,
        String orgPath,
        List<String> roles,
        String auditOrgPrefix
) {
    public static final String ROLE_HANDLER = "ROLE_HANDLER";
    public static final String ROLE_CITY_AUDITOR = "ROLE_CITY_AUDITOR";

    public boolean isCityAuditor() {
        return roles != null && roles.contains(ROLE_CITY_AUDITOR)
                && auditOrgPrefix != null && !auditOrgPrefix.isBlank();
    }

    /**
     * ABAC 案件级数据权限判定：
     * - 市局法制审核员：案件 orgPath 以 auditOrgPrefix 开头即放行；
     * - 基层办案民警：必须同单位（orgId 一致）且在主办/协办列表（handlerIds）中。
     */
    public boolean canAccessCase(String caseOrgId, String caseOrgPath, List<String> handlerIds) {
        if (isCityAuditor()) {
            return caseOrgPath != null && caseOrgPath.startsWith(auditOrgPrefix);
        }
        return orgId != null && orgId.equals(caseOrgId)
                && handlerIds != null && handlerIds.contains(userId);
    }
}
