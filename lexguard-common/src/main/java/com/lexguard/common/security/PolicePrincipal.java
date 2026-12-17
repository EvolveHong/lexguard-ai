package com.lexguard.common.security;

import java.util.List;

/**
 * 民警权威身份主体（不可变 Record）。
 * <p>
 * 核心安全不变式：始终由服务端验签 JWT 解析得到，绝不由前端请求参数或大模型 Tool 入参决定；
 * 作为全平台 ABAC（基于属性的访问控制）唯一判定依据，支撑 MySQL / ES / Neo4j 跨存储引擎数据权限前置下推。
 *
 * @param userId         民警唯一警号/用户 ID（如 {@code P10086}）
 * @param userName       民警姓名（如 {@code 张警官}）
 * @param orgId          所属办案单位 ID（如 {@code ORG_CHENGDONG}）
 * @param orgName        所属办案单位名称（如 {@code 城东派出所}）
 * @param orgPath        所属单位层级编码路径（如 {@code 3301/330102}）
 * @param roles          已授予角色编码列表（取值见 {@link #ROLE_HANDLER}、{@link #ROLE_CITY_AUDITOR}）
 * @param auditOrgPrefix 市局法制审核员的管辖单位路径前缀（如 {@code 3301/}；基层民警通常为 {@code null} 或空串）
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
    /** 角色常量：基层办案民警（仅可访问本单位且本人为主办/协办的案件） */
    public static final String ROLE_HANDLER = "ROLE_HANDLER";
    /** 角色常量：市局法制审核员（可跨派出所审阅 {@code auditOrgPrefix} 管辖树下的全部案件） */
    public static final String ROLE_CITY_AUDITOR = "ROLE_CITY_AUDITOR";

    /**
     * 判断当前民警是否为合法的市局法制审核员。
     * <p>
     * 为什么同时校验角色与 {@code auditOrgPrefix} 非空：
     * 防止仅有角色标识但未配置管辖路径前缀的异常账号通过 {@code startsWith("")} 意外越权访问全库数据。
     *
     * @return {@code true} 表示具备市局法制跨所审核资格
     */
    public boolean isCityAuditor() {
        return roles != null && roles.contains(ROLE_CITY_AUDITOR)
                && auditOrgPrefix != null && !auditOrgPrefix.isBlank();
    }

    /**
     * ABAC 案件级数据权限统一判定：
     * <ul>
     *   <li><b>市局法制审核员</b>：案件所属单位路径 {@code caseOrgPath} 以 {@code auditOrgPrefix} 开头即放行；</li>
     *   <li><b>基层办案民警</b>：必须同时满足“同办案单位（{@code orgId} 相等）”且“本人在主办/协办列表（{@code handlerIds}）中”，默认拒绝跨所或非本人经办案件。</li>
     * </ul>
     *
     * @param caseOrgId   目标案件所属办案单位 ID
     * @param caseOrgPath 目标案件所属单位层级路径（如 {@code 3301/330103}）
     * @param handlerIds  目标案件的主办/协办民警警号集合
     * @return {@code true} 表示允许访问该案件及其关联笔录、图谱与办案区状态
     */
    public boolean canAccessCase(String caseOrgId, String caseOrgPath, List<String> handlerIds) {
        if (isCityAuditor()) {
            return caseOrgPath != null && caseOrgPath.startsWith(auditOrgPrefix);
        }
        return orgId != null && orgId.equals(caseOrgId)
                && handlerIds != null && handlerIds.contains(userId);
    }
}
