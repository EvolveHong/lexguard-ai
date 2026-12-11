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

class CommonUtilitiesTest {

    @Test
    void jwtAndAbacShouldWorkCorrectly() {
        JwtTokenProvider jwt = new JwtTokenProvider(JwtTokenProvider.DEFAULT_DEV_SECRET, 3600);
        PolicePrincipal handler = new PolicePrincipal(
                "P10086", "张警官", "ORG_CHENGDONG", "城东派出所", "3301/330102",
                List.of(PolicePrincipal.ROLE_HANDLER), null
        );
        String token = jwt.createToken(handler);
        PolicePrincipal parsed = jwt.parseToken("Bearer " + token);

        assertThat(parsed.userId()).isEqualTo("P10086");
        assertThat(parsed.canAccessCase("ORG_CHENGDONG", "3301/330102", List.of("P10086", "P10087"))).isTrue();
        assertThat(parsed.canAccessCase("ORG_CHENGXI", "3301/330103", List.of("P20001"))).isFalse();

        PolicePrincipal auditor = new PolicePrincipal(
                "P90001", "市局法制审核员", "ORG_CITY", "杭州市公安局", "3301",
                List.of(PolicePrincipal.ROLE_CITY_AUDITOR), "3301/"
        );
        assertThat(auditor.canAccessCase("ORG_CHENGXI", "3301/330103", List.of("P20001"))).isTrue();
    }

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

    @Test
    void normalizeWithMappingAndPinyinShouldBeAccurate() {
        String raw = "答：收了 赌咨 3 万余元。";
        TextNormalizeUtil.NormalizedText norm = TextNormalizeUtil.normalizeWithMapping(raw);
        assertThat(norm.normalized()).isEqualTo("答:收了赌咨3万余元。");
        int normIdx = norm.normalized().indexOf("赌咨3");
        int origStart = norm.origIndexMap()[normIdx];
        int origEnd = norm.origIndexMap()[normIdx + "赌咨3".length() - 1] + 1;
        assertThat(raw.substring(origStart, origEnd)).isEqualTo("赌咨 3");

        assertThat(TextNormalizeUtil.toPinyin("李明")).isEqualTo(TextNormalizeUtil.toPinyin("李铭"));
        assertThat(PiiMaskUtil.maskIdNo("330102199001011234")).isEqualTo("330102********1234");
    }
}
