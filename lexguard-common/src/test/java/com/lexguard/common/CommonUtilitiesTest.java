package com.lexguard.common;

import com.lexguard.common.model.NoteQaVo;
import com.lexguard.common.security.JwtTokenProvider;
import com.lexguard.common.security.PolicePrincipal;
import com.lexguard.common.util.NoteHtmlParser;
import com.lexguard.common.util.PiiMaskUtil;
import com.lexguard.common.util.TextNormalizeUtil;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code lexguard-common} 公共基础能力单元测试套件。
 * <p>
 * 覆盖四微服务共同依赖的核心纯函数与安全组件：
 * JWT 签发/验签与 ABAC 权限判定、笔录 HTML 权威解析、文本归一化下标回映、拼音同音对齐与身份证脱敏。
 */
class CommonUtilitiesTest {

    /**
     * 场景：民警 JWT 签发/验签与双角色 ABAC 案件数据权限校验。
     * 核心断言：
     * 1) 签发令牌加上 "Bearer " 前缀后可无损还原出民警身份主体；
     * 2) 基层办案民警（ROLE_HANDLER）仅能访问本单位且本人在办案人列表中的案件，跨单位案件被拦截；
     * 3) 市局法制审核员（ROLE_CITY_AUDITOR）可凭 auditOrgPrefix（3301/）跨派出所访问下辖任意单位案件。
     */
    @Test
    void jwtAndAbacShouldWorkCorrectly() {
        JwtTokenProvider jwt = new JwtTokenProvider(JwtTokenProvider.DEFAULT_DEV_SECRET, 3600);
        PolicePrincipal handler = new PolicePrincipal(
                "P10086", "张警官", "ORG_CHENGDONG", "城东派出所", "3301/330102",
                List.of(PolicePrincipal.ROLE_HANDLER), null
        );
        String token = jwt.createToken(handler);
        PolicePrincipal parsed = jwt.parseToken("Bearer " + token);

        // 验证 JWT 还原与基层民警同所放行 / 跨所拦截
        assertThat(parsed.userId()).isEqualTo("P10086");
        assertThat(parsed.canAccessCase("ORG_CHENGDONG", "3301/330102", List.of("P10086", "P10087"))).isTrue();
        assertThat(parsed.canAccessCase("ORG_CHENGXI", "3301/330103", List.of("P20001"))).isFalse();

        // 验证市局法制审核员按管辖单位路径前缀跨派出所放行
        PolicePrincipal auditor = new PolicePrincipal(
                "P90001", "市局法制审核员", "ORG_CITY", "杭州市公安局", "3301",
                List.of(PolicePrincipal.ROLE_CITY_AUDITOR), "3301/"
        );
        assertThat(auditor.canAccessCase("ORG_CHENGXI", "3301/330103", List.of("P20001"))).isTrue();
    }

    /**
     * 场景：富文本笔录 HTML 段落权威清洗解析（含脚本注入、内联加粗标签与 &nbsp; 实体）。
     * 核心断言：
     * 1) <script> 恶意节点被彻底剥离，内联 <b> 标签被展平且保留正文；
     * 2) HTML 实体 &nbsp; 被规整为普通半角空格；
     * 3) 根据 class 准确识别 Q/A 发言角色，并生成非空 MD5 内容指纹 plainHash。
     */
    @Test
    void htmlParserShouldStripTagsDecodeEntitiesAndPreserveOffsets() {
        List<String> raw = List.of(
                "<p p_id=\"QA_01\" class=\"question\" data-time=\"2026-07-16 10:01:00\">问：2026年7月15日晚你在哪里？<script>alert(1)</script></p>",
                "<p p_id=\"QA_02\" class=\"answer\">答：我在城东棋牌室组织了5个人<b>打牌</b>，收了&nbsp;赌咨3万余元。</p>"
        );
        List<NoteQaVo> list = NoteHtmlParser.parseSegments(raw);
        assertThat(list).hasSize(2);
        assertThat(list.get(0).getQaRole()).isEqualTo("Q");
        assertThat(list.get(0).getPlainText()).isEqualTo("问：2026年7月15日晚你在哪里？");
        assertThat(list.get(1).getQaRole()).isEqualTo("A");
        assertThat(list.get(1).getPlainText()).isEqualTo("答：我在城东棋牌室组织了5个人打牌，收了 赌咨3万余元。");
        assertThat(list.get(1).getPlainHash()).isNotBlank();
    }

    /**
     * 场景：L1.5 归一化重定位下标回映、同音实体拼音对齐与 18 位身份证脱敏。
     * 核心断言：
     * 1) 去除所有空格且全角冒号转半角后，在归一化串中定位“赌咨3”可通过 origIndexMap 精确映射回原文含空格片段“赌咨 3”；
     * 2) 同音异形涉案人名（“李明”与“李铭”）转换后的无声调拼音完全一致；
     * 3) 18 位二代身份证号按“前 6 + 8 个星号 + 后 4”规则完成脱敏。
     */
    @Test
    void normalizeWithMappingAndPinyinShouldBeAccurate() {
        String raw = "答：收了 赌咨 3 万余元。";
        TextNormalizeUtil.NormalizedText norm = TextNormalizeUtil.normalizeWithMapping(raw);
        assertThat(norm.normalized()).isEqualTo("答:收了赌咨3万余元。");
        // 将归一化文本中命中的半开区间 [normIdx, normIdx + len) 通过 origIndexMap 还原为原文精确起止下标
        int normIdx = norm.normalized().indexOf("赌咨3");
        int origStart = norm.origIndexMap()[normIdx];
        int origEnd = norm.origIndexMap()[normIdx + "赌咨3".length() - 1] + 1;
        assertThat(raw.substring(origStart, origEnd)).isEqualTo("赌咨 3");

        assertThat(TextNormalizeUtil.toPinyin("李明")).isEqualTo(TextNormalizeUtil.toPinyin("李铭"));
        assertThat(PiiMaskUtil.maskIdNo("330102199001011234")).isEqualTo("330102********1234");
    }
}
