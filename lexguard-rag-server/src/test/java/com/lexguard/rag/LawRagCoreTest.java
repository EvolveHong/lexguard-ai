package com.lexguard.rag;

import com.lexguard.rag.client.BailianQueryRewriteClient;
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

        // 多列举长条第七十二条（>220字含列举项）必须拆出子块，且（一）项自动注入冒号引导句 + 《法名》章节前缀
        boolean foundInjectedEnum = report.getChildren().stream()
                .anyMatch(c -> c.getText().contains("《治安管理处罚法》第三章 违反治安管理的行为和处罚 第七十二条")
                        && c.getText().contains("有下列情形之一的")
                        && c.getText().contains("（一）非法持有鸦片"));
        assertThat(foundInjectedEnum).isTrue();
        assertThat(report.getCharLossRate()).isLessThan(1.0);
    }

    @Test
    void splitterShouldNotSwallowVerbStartedArticlesAndShouldCascadeChapterSection() {
        String sample = """
                第二章 处罚的种类和适用
                第十条 处罚种类包括警告、罚款、拘留。
                第十一条 办理案件所查获的违禁品应当依法收缴处理。
                第三章 违法行为和处罚
                第一节 调  查
                第十二条 执行本节措施时，应当遵循法定程序。
                第三章规定的加重情形依法适用。
                第四章 附  则
                第十三条 处罚决定应当依法公开接受监督。
                """;

        LawSplitReport r = splitter.split(
                "DEMO_CASCADE", "示例处罚法", "v1", "STATUTE",
                "2026-01-01", "9999-12-31", sample
        );

        assertThat(r.getArticleCount()).isEqualTo(4);
        assertThat(r.getMissingArticleNos()).isEmpty();
        assertThat(r.getParents().get(1).getArticleNo()).isEqualTo("第十一条");
        assertThat(r.getParents().get(1).getChapterTitle()).isEqualTo("第二章 处罚的种类和适用");
        assertThat(r.getParents().get(2).getChapterTitle()).isEqualTo("第三章 违法行为和处罚 / 第一节 调查");
        // 正文中的“第三章规定的加重情形依法适用。”不得被误吞为章节标题
        assertThat(r.getParents().get(2).getFullText()).contains("第三章规定的加重情形依法适用。");
        // 进入新章第四章时必须清空旧节，同时公文拉宽空格“附  则”应规范为“附则”
        assertThat(r.getParents().get(3).getChapterTitle()).isEqualTo("第四章 附则");
    }

    @Test
    void splitterShouldDistinguishClausesAndItemsWithoutEmptyLeadInOrDuplicateArticleNo() {
        String multiClauseAndItems = """
                第五章 执法监督
                第一百三十九条 人民警察办理治安案件，有下列行为之一的，依法给予处分；构成犯罪的，依法追究刑事责任：
                （一）刑讯逼供、体罚、打骂、虐待、侮辱他人的；
                （二）超过询问查证的时间限制人身自由的；
                （三）不执行罚款决定与罚款收缴分离制度或者不按规定将罚没的财物上缴国库或者依法处理的；
                （四）私分、侵占、挪用、故意损毁所收缴、追缴、扣押的财物的；
                （五）剪接、删改、损毁、丢失办理治安案件的同步录音录像资料的。
                办理治安案件的公安机关有前款所列行为的，对负有责任的领导人员和直接责任人员，依法给予处分。
                """;

        LawSplitReport r = splitter.split(
                "DEMO_CLAUSE", "治安管理处罚法", "2026_v1", "STATUTE",
                "2026-01-01", "9999-12-31", multiClauseAndItems
        );

        // 应产出 6 个子块：5 个第1款（含冒号引导句+各项）+ 1 个第2款，绝不产出空壳引导句也不把（一）标成第2款
        assertThat(r.getChildren()).hasSize(6);
        assertThat(r.getChildren().get(0).getText())
                .startsWith("《治安管理处罚法》第五章 执法监督 第一百三十九条 第1款：人民警察办理治安案件")
                .contains("（一）刑讯逼供")
                .doesNotContain("第一百三十九条 第1款：第一百三十九条");
        assertThat(r.getChildren().get(4).getText())
                .startsWith("《治安管理处罚法》第五章 执法监督 第一百三十九条 第1款：")
                .contains("（五）剪接、删改");
        assertThat(r.getChildren().get(5).getText())
                .startsWith("《治安管理处罚法》第五章 执法监督 第一百三十九条 第2款：办理治安案件的公安机关有前款所列行为的");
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

        // 验证 Query Rewrite 禁猜条号兜底清洗：用户未提条号时自动剥离模型猜出的条号，用户主动提及则保留
        assertThat(BailianQueryRewriteClient.sanitizeArticleGuess("依据治安管理处罚法第七十条及刑法第303条处罚", false))
                .doesNotContain("第七十条")
                .doesNotContain("第303条");
        assertThat(BailianQueryRewriteClient.sanitizeArticleGuess("治安管理处罚法第八十二条赌博处罚", true))
                .contains("第八十二条");
    }
}
