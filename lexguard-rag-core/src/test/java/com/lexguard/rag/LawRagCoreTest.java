package com.lexguard.rag;

import com.lexguard.rag.model.LawCitationVerifyResult;
import com.lexguard.rag.model.LawSearchHit;
import com.lexguard.rag.model.LawSplitReport;
import com.lexguard.rag.service.LawCitationVerifier;
import com.lexguard.rag.service.LawParentChildSplitter;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class LawRagCoreTest {

    private final LawParentChildSplitter splitter = new LawParentChildSplitter();
    private final LawCitationVerifier verifier = new LawCitationVerifier();

    @Test
    void chineseArticleSeqParserShouldHandleStandardAndSubArticles() {
        assertThat(LawParentChildSplitter.parseChineseArticleSeq("一", null)).isEqualTo(1.0);
        assertThat(LawParentChildSplitter.parseChineseArticleSeq("十", null)).isEqualTo(10.0);
        assertThat(LawParentChildSplitter.parseChineseArticleSeq("七十", null)).isEqualTo(70.0);
        assertThat(LawParentChildSplitter.parseChineseArticleSeq("一百零五", null)).isEqualTo(105.0);
        assertThat(LawParentChildSplitter.parseChineseArticleSeq("一百三十三", "一")).isEqualTo(133.1);
        assertThat(LawParentChildSplitter.parseChineseArticleSeq("二百六十四", null)).isEqualTo(264.0);
        assertThat(LawParentChildSplitter.parseChineseArticleSeq("71", null)).isEqualTo(71.0);
        assertThat(LawParentChildSplitter.parseChineseArticleSeq("133", "1")).isEqualTo(133.1);
        assertThat(LawParentChildSplitter.parseArticleNoLabel("第71条")).isEqualTo(71.0);

        String arabicSample = "第一章 总则\n第1条 第一条示例正文。\n第2条 第二条示例正文。\n第3条之1 第三条之一示例正文。";
        LawSplitReport r = splitter.split("DEMO_ARABIC", "示例规范", "v1", "STATUTE", "2026-01-01", "9999-12-31", arabicSample);
        assertThat(r.getArticleCount()).isEqualTo(3);
        assertThat(r.getMissingArticleNos()).isEmpty();
    }

    @Test
    void splitterShouldGuardCrossReferenceAndInjectLeadInAndAuditGaps() {
        String statute = """
                第三章 违反治安管理的行为和处罚
                第七十条 以营利为目的，为赌博提供条件的，处五日以下拘留；情节严重的，依照本法
                第七十一条的规定处罚，并处五百元以上三千元以下罚款。
                第七十二条 有下列情形之一的，处十日以上十五日以下拘留，可以并处三千元以下罚款，且对于屡教不改、组织多人共同参与、造成严重社会危害或者在公共场所公然实施违法行为的，应当依法从重处罚并收缴全部违法所得与作案工具：
                （一）非法持有鸦片不满二百克、海洛因或者甲基苯丙胺不满十克或者其他少量毒品的，经查证属实且尚不构成刑事犯罪的；
                （二）向他人提供毒品或者容留他人在隐蔽场所吸食、注射毒品的，情节尚未达到刑事立案追诉标准的；
                （三）吸食、注射毒品或者教唆、引诱、欺骗他人吸食、注射毒品的，应当责令接受社区戒毒并依法登记。
                """;

        LawSplitReport report = splitter.split(
                "LAW_ZAGL_CF", "治安管理处罚法", "2012_v1", "STATUTE",
                "2013-01-01", "9999-12-31", statute
        );

        // 第七十一条的规定处罚 必须被 REF_HINT 拦截，只切出 第七十条 与 第七十二条
        assertThat(report.getArticleCount()).isEqualTo(2);
        assertThat(report.getParents().get(0).getArticleNo()).isEqualTo("第七十条");
        assertThat(report.getParents().get(0).getFullText()).contains("第七十一条的规定处罚");
        assertThat(report.getParents().get(1).getArticleNo()).isEqualTo("第七十二条");

        // 连续性审计必须精准告警缺失“第71条”
        assertThat(report.getMissingArticleNos()).containsExactly("第71条");

        // 长条第七十二条（>350字）必须拆出子块，且（一）项自动注入冒号引导句 + 《法名》章节前缀
        boolean foundInjectedEnum = report.getChildren().stream()
                .anyMatch(c -> c.getText().contains("《治安管理处罚法》第三章 违反治安管理的行为和处罚 第七十二条")
                        && c.getText().contains("有下列情形之一的")
                        && c.getText().contains("（一）非法持有鸦片"));
        assertThat(foundInjectedEnum).isTrue();
        assertThat(report.getCharLossRate()).isLessThan(1.0);
    }

    @Test
    void citationVerifierShouldVerifyRealQuoteAndRejectHallucination() {
        LawSearchHit hit = LawSearchHit.builder()
                .parentId("LAW_ZAGL_CF_2012_v1_ART70")
                .lawCode("LAW_ZAGL_CF")
                .lawName("治安管理处罚法")
                .version("2012_v1")
                .articleNo("第七十条")
                .fullText("第七十条 以营利为目的，为赌博提供条件的，或者参与赌博赌资较大的，处五日以下拘留或者五百元以下罚款；情节严重的，处十日以上十五日以下拘留，并处五百元以上三千元以下罚款。")
                .build();

        LawCitationVerifyResult exact = verifier.verify("以营利为目的，为赌博提供条件的，或者参与赌博赌资较大的", List.of(hit));
        assertThat(exact.isVerified()).isTrue();
        assertThat(exact.getParentId()).isEqualTo("LAW_ZAGL_CF_2012_v1_ART70");
        assertThat(exact.getMatchLevel()).isEqualTo("EXACT_SUBSTRING");

        LawCitationVerifyResult fake = verifier.verify("第九百九十九条 凡打麻将一律没收全部房产并判处无期徒刑。", List.of(hit));
        assertThat(fake.isVerified()).isFalse();
    }
}
