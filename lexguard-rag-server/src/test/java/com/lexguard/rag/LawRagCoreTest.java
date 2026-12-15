package com.lexguard.rag;

import com.lexguard.rag.client.BailianQueryRewriteClient;
import com.lexguard.rag.client.LawDocTypeClassifier;
import com.lexguard.rag.client.VisualLayoutParser;
import com.lexguard.rag.config.LexGuardLlmProperties;
import com.lexguard.rag.model.LawCitationVerifyResult;
import com.lexguard.rag.model.LawParentChunk;
import com.lexguard.rag.model.LawSearchHit;
import com.lexguard.rag.model.LawSplitReport;
import com.lexguard.rag.service.HtmlTableFlattener;
import com.lexguard.rag.service.LawCitationVerifier;
import com.lexguard.rag.service.LawDocParser;
import com.lexguard.rag.service.LawParentChildSplitter;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.junit.jupiter.api.Test;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STMerge;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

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

    @Test
    void constitutionPreambleShouldBePreservedWithZeroLossAndParagraphChildren() {
        String constitutionSample = """
                中华人民共和国宪法
                （1982年12月4日第五届全国人民代表大会第五次会议通过，2018年3月11日第五次修正）
                目  录
                序  言
                中国是世界上历史最悠久的国家之一。中国各族人民共同创造了光辉灿烂的文化，具有光荣的革命传统。
                本宪法以法律的形式确认了中国各族人民奋斗的成果，规定了国家的根本制度和根本任务，是国家的根本法，具有最高的法律效力。全国各族人民、一切国家机关和武装力量、各政党和各社会团体、各企业事业组织，都必须以宪法为根本的活动准则，并且负有维护宪法尊严、保证宪法实施的职责。
                中华人民共和国成立以后，我国社会逐步实现了由新民主主义到社会主义的过渡。生产资料私有制的社会主义改造已经完成，人剥削人的制度已经消灭，社会主义制度已经确立。
                第一章 总  纲
                第一条 中华人民共和国是工人阶级领导的、以工农联盟为基础的人民民主专政的社会主义国家。
                第二条 中华人民共和国的一切权力属于人民。
                """;

        LawSplitReport r = splitter.split(
                "LAW_XF", "中华人民共和国宪法", "2018_v1", "STATUTE",
                "2018-03-11", "9999-12-31", constitutionSample
        );

        // 应切出 3 个父块：序言(seq=0) + 第一条 + 第二条，0 漏条，失真率 0%
        assertThat(r.getDocType()).isEqualTo("STATUTE");
        assertThat(r.getArticleCount()).isEqualTo(3);
        assertThat(r.getMissingArticleNos()).isEmpty();
        assertThat(r.getCharLossRate()).isEqualTo(0.0);
        assertThat(r.getParents().getFirst().getArticleNo()).isEqualTo("序言");
        assertThat(r.getParents().getFirst().getArticleSeq()).isEqualTo(0.0);
        assertThat(r.getParents().getFirst().getFullText()).contains("具有最高的法律效力");
        // 序言子块按自然段拆，不胡乱套用立法“第1款”标签
        assertThat(r.getChildren().getFirst().getText())
                .startsWith("《中华人民共和国宪法》序言 ")
                .doesNotContain("第1款");
    }

    @Test
    void caseAndGuidelineShouldNeverBeHijackedByQuotedLawArticles() {
        String judgment = """
                杭州市某区人民法院刑事判决书
                被告人张某，男，1990年出生，因涉嫌开设赌场罪于2026年7月被逮捕。
                经审理查明：2026年7月15日，被告人张某在城东棋牌室以营利为目的组织赌博并抽水3万余元。
                本院认为：被告人张某的行为已构成开设赌场罪。相关法律规定如下：
                第三百零三条 以营利为目的，聚众赌博或者以赌博为业的，处三年以下有期徒刑、拘役或者管制，并处罚金。
                判决如下：被告人张某犯开设赌场罪，判处有期徒刑一年，并处罚金人民币二万元。
                """;

        LawSplitReport caseReport = splitter.split(
                "CASE_001", "张某开设赌场案判决书", "2026_v1", "CASE",
                "2026-08-01", "9999-12-31", judgment
        );
        // 绝不能被正文引用的“第三百零三条”劫持成成文法！
        assertThat(caseReport.getDocType()).isEqualTo("CASE");
        assertThat(caseReport.getMissingArticleNos()).isEmpty();
        assertThat(caseReport.getParents().stream().map(LawParentChunk::getArticleNo).toList())
                .contains("被告人", "经审理查明", "本院认为", "判决如下")
                .doesNotContain("第三百零三条");
        assertThat(caseReport.getCharLossRate()).isEqualTo(0.0);

        String guideline = """
                省公安厅关于办理赌博违法案件裁量指导意见
                一、赌资较大的认定标准
                本省行政区域内参与赌博人均赌资500元以上或者现场收缴赌资2000元以上的，属于赌资较大。
                二、引用法律条款注意事项
                第八十二条 以营利为目的，为赌博提供条件的，处五日以下拘留或者一千元以下罚款。
                """;
        LawSplitReport guideReport = splitter.split(
                "GUIDE_001", "赌博裁量指导意见", "2026_v1", "GUIDELINE",
                "2026-01-01", "9999-12-31", guideline
        );
        assertThat(guideReport.getDocType()).isEqualTo("GUIDELINE");
        assertThat(guideReport.getMissingArticleNos()).isEmpty();
        assertThat(guideReport.getParents().stream().map(LawParentChunk::getArticleNo).toList())
                .doesNotContain("第八十二条");
    }

    @Test
    void interpretationShouldRouteBetweenStatuteAndGuidelineByCoverage() {
        String replyInterpretation = """
                最高人民法院关于网络赌博定性问题的批复
                一、关于网络抽头渔利的定性
                利用微信群组织打牌抽水的，应当认定为开设赌场。引述原法条如下：
                第三百零三条 以营利为目的，聚众赌博或者以赌博为业的，处三年以下有期徒刑。
                二、关于从犯认定标准
                在群内仅负责发包记账且获利较少的，可依法从轻或者减轻处罚。
                """;
        LawSplitReport replyReport = splitter.split(
                "INT_REPLY", "网络赌博定性批复", "2026_v1", "INTERPRETATION",
                "2026-01-01", "9999-12-31", replyInterpretation
        );
        // 仅偶发引用 1 条法条，必须走公文标题树而非成文法
        assertThat(replyReport.getDocType()).isEqualTo("INTERPRETATION");
        assertThat(replyReport.getParents().stream().map(LawParentChunk::getArticleNo).toList())
                .doesNotContain("第三百零三条");
    }

    @Test
    void stratifiedSamplingShouldCaptureHeadMiddleAndTailBeyondLongPreamble() {
        String shortDoc = "第一章 总则\n第一条 本法适用于短期测试。";
        String shortSample = LawDocTypeClassifier.buildStratifiedSample(shortDoc);
        assertThat(shortSample).contains("【全文").contains("第一条 本法适用于短期测试。");

        // 构造类似《宪法》的超长序言（~2200字）+ 中间法条 + 末尾附则，验证首中尾抽样绕过序言直击正文
        StringBuilder longStatute = new StringBuilder();
        longStatute.append("中华人民共和国示例根本法\n序言\n");
        for (int i = 1; i <= 55; i++) {
            longStatute.append("序言历史论述第").append(i).append("段：国家坚持法治建设与宪法最高法律效力原则，推进依法行政与社会治理现代化。\n");
        }
        longStatute.append("第一章 总纲\n");
        for (int i = 1; i <= 45; i++) {
            longStatute.append("第").append(i).append("条 国家保护公民合法权益与公共秩序，严格规范行政处罚与刑事司法衔接程序，条文序号")
                    .append(i).append("。\n");
        }
        longStatute.append("附则\n本法自2026年1月1日起施行。");

        String sample = LawDocTypeClassifier.buildStratifiedSample(longStatute.toString());
        assertThat(sample).contains("【首段").contains("【中段").contains("【尾段");
        assertThat(sample).contains("中华人民共和国示例根本法");
        assertThat(sample).contains("附则").contains("自2026年1月1日起施行");
        // 中段应落在法条主体区域（而非全部被 2200 字序言占据）
        String middleSection = sample.substring(sample.indexOf("【中段"), sample.indexOf("【尾段"));
        assertThat(middleSection).containsPattern("第\\d+条");
        // 控制在合理 Token 预算内（~2300 字 + 分段标签）
        assertThat(sample.length()).isLessThan(2800);
    }

    @Test
    void fingerprintAndHeuristicFallbackShouldAccuratelyRouteAllFourDocTypes() {
        // 1. 长序言成文法 -> STATUTE
        String statuteText = "中华人民共和国宪法\n序言\n" + "序言段落内容。\n".repeat(40)
                + "第一章 总纲\n第一条 国体。\n第二条 权力属于人民。\n第三条 民主集中制。\n附则\n本法自公布之日起施行。";
        LawDocTypeClassifier.StructuralFingerprint sf1 = LawDocTypeClassifier.extractFingerprint(statuteText);
        assertThat(sf1.articleLineCount()).isEqualTo(3);
        assertThat(sf1.hasFirstArticle()).isTrue();
        assertThat(sf1.hasStatuteEndingClause()).isTrue();
        assertThat(LawDocTypeClassifier.heuristicFallback("中华人民共和国宪法", "constitution.docx", sf1, "测试").docType())
                .isEqualTo("STATUTE");

        // 2. 判决书（哪怕正文引用了法条）-> CASE
        String caseText = """
                杭州市某区人民法院刑事判决书
                被告人张某，男，1990年出生。
                经审理查明：被告人张某组织赌博抽水获利。
                本院认为：构成开设赌场罪，相关法条如下：
                第三百零三条 以营利为目的，聚众赌博的，处三年以下有期徒刑。
                判决如下：判处有期徒刑一年。
                审判长 王某
                """;
        LawDocTypeClassifier.StructuralFingerprint sf2 = LawDocTypeClassifier.extractFingerprint(caseText);
        assertThat(sf2.caseAnchorCount()).isGreaterThanOrEqualTo(4);
        assertThat(LawDocTypeClassifier.heuristicFallback("张某案判决书", "case.pdf", sf2, "测试").docType())
                .isEqualTo("CASE");

        // 3. 省厅红头裁量基准（含引用法条）-> GUIDELINE
        String guideText = """
                省公安厅关于办理赌博案件行政处罚裁量基准的通知
                一、赌资较大标准
                人均赌资500元以上属于赌资较大。
                二、引用条款说明
                第八十二条 为赌博提供条件的，处五日以下拘留或者一千元以下罚款。
                三、执行要求
                各地公安机关严格遵照执行。
                """;
        LawDocTypeClassifier.StructuralFingerprint sf3 = LawDocTypeClassifier.extractFingerprint(guideText);
        assertThat(sf3.guidelineHeadingCount()).isGreaterThanOrEqualTo(3);
        assertThat(LawDocTypeClassifier.heuristicFallback("赌博裁量基准通知", "notice.docx", sf3, "测试").docType())
                .isEqualTo("GUIDELINE");

        // 4. 最高法司法解释 -> INTERPRETATION
        String interpText = """
                最高人民法院关于办理赌博刑事案件具体应用法律若干问题的解释
                第一条 以营利为目的，组织三人以上赌博抽头渔利累计五千元以上的，属于聚众赌博。
                第二条 在计算机网络上建立赌博网站的，属于开设赌场。
                """;
        LawDocTypeClassifier.StructuralFingerprint sf4 = LawDocTypeClassifier.extractFingerprint(interpText);
        assertThat(LawDocTypeClassifier.heuristicFallback("最高人民法院关于办理赌博刑事案件的解释", "interp.docx", sf4, "测试").docType())
                .isEqualTo("INTERPRETATION");
    }

    @Test
    void htmlTableFlattenerShouldResolveRowspanColspanAndStitchCrossPageTables() {
        String twoPageHtml = """
                <p>一、赌博案件裁量基准表</p>
                <table>
                  <thead>
                    <tr><th rowspan="2">违法行为</th><th rowspan="2">裁量阶次</th><th colspan="2">处罚标准</th></tr>
                    <tr><th>拘留</th><th>罚款</th></tr>
                  </thead>
                  <tbody>
                    <tr><td rowspan="2">为赌博提供条件</td><td>情节较轻</td><td>五日以下</td><td>一千元以下</td></tr>
                    <tr><td>情节严重</td><td>十日以上十五日以下</td><td>一千元以上五千元以下</td></tr>
                  </tbody>
                </table>
                """ + "\n" + HtmlTableFlattener.PAGE_BREAK_MARKER + "\n第 2 页\n" + """
                <table>
                  <thead>
                    <tr><th rowspan="2">违法行为</th><th rowspan="2">裁量阶次</th><th colspan="2">处罚标准</th></tr>
                    <tr><th>拘留</th><th>罚款</th></tr>
                  </thead>
                  <tbody>
                    <tr><td>利用网络组织赌博</td><td>从重处罚</td><td>十五日</td><td>五千元</td></tr>
                  </tbody>
                </table>
                <p>【图表说明】办案流程图：受案登记 -> 调查取证 -> 法制审核 -> 行政处罚决定。</p>
                """;

        String flattened = HtmlTableFlattener.flattenMixedHtmlContent(twoPageHtml);
        List<String> lines = List.of(flattened.split("\n"));

        assertThat(lines).anyMatch(l -> l.contains("一、赌博案件裁量基准表"));
        List<String> recordLines = lines.stream().filter(l -> l.startsWith("【表格记录】")).toList();
        assertThat(recordLines).hasSize(3);
        assertThat(recordLines.get(0))
                .contains("违法行为：为赌博提供条件")
                .contains("裁量阶次：情节较轻")
                .contains("处罚标准-拘留：五日以下")
                .contains("处罚标准-罚款：一千元以下");
        assertThat(recordLines.get(1))
                .contains("违法行为：为赌博提供条件")
                .contains("裁量阶次：情节严重")
                .contains("处罚标准-罚款：一千元以上五千元以下");
        assertThat(recordLines.get(2))
                .contains("违法行为：利用网络组织赌博")
                .contains("处罚标准-拘留：十五日");
        assertThat(lines).anyMatch(l -> l.startsWith("【图表说明】") && l.contains("法制审核"));
    }

    @Test
    void docxParserShouldExtractParagraphsAndMergedNativeTablesInOrder() throws IOException {
        byte[] docxBytes;
        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            doc.createParagraph().createRun().setText("一、行政处罚裁量标准");
            XWPFTable table = doc.createTable(3, 3);
            table.getRow(0).getCell(0).setText("违法行为");
            table.getRow(0).getCell(1).setText("情形");
            table.getRow(0).getCell(2).setText("处罚幅度");

            table.getRow(1).getCell(0).setText("参与赌博");
            table.getRow(1).getCell(0).getCTTc().addNewTcPr().addNewVMerge().setVal(STMerge.RESTART);
            table.getRow(1).getCell(1).setText("赌资较大");
            table.getRow(1).getCell(2).setText("五日以下拘留或者一千元以下罚款");

            table.getRow(2).getCell(0).getCTTc().addNewTcPr().addNewVMerge().setVal(STMerge.CONTINUE);
            table.getRow(2).getCell(1).setText("情节严重");
            table.getRow(2).getCell(2).setText("十日以上十五日以下拘留并处一千元以上五千元以下罚款");

            doc.createParagraph().createRun().setText("二、附则执行说明");
            doc.write(out);
            docxBytes = out.toByteArray();
        }

        LawDocParser parser = new LawDocParser();
        String parsed = parser.parseToCleanText("裁量基准.docx", new ByteArrayInputStream(docxBytes));
        List<String> lines = List.of(parsed.split("\n"));

        assertThat(lines).hasSize(4);
        assertThat(lines.get(0)).isEqualTo("一、行政处罚裁量标准");
        assertThat(lines.get(1)).isEqualTo("【表格记录】违法行为：参与赌博 | 情形：赌资较大 | 处罚幅度：五日以下拘留或者一千元以下罚款");
        assertThat(lines.get(2)).isEqualTo("【表格记录】违法行为：参与赌博 | 情形：情节严重 | 处罚幅度：十日以上十五日以下拘留并处一千元以上五千元以下罚款");
        assertThat(lines.get(3)).isEqualTo("二、附则执行说明");
    }

    @Test
    void pdfPerPagePrecheckShouldSkipPlainTextPageAndRouteTablePageToVisualParser() throws IOException {
        byte[] pdfBytes;
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page1 = new PDPage();
            document.addPage(page1);
            try (PDPageContentStream cs = new PDPageContentStream(document, page1)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                cs.newLineAtOffset(72, 700);
                cs.showText("Article 1 Plain electronic text page without any table lines or images.");
                cs.endText();
            }

            PDPage page2 = new PDPage();
            document.addPage(page2);
            try (PDPageContentStream cs = new PDPageContentStream(document, page2)) {
                for (int i = 0; i < 4; i++) {
                    float y = 600 - i * 30;
                    cs.moveTo(60, y);
                    cs.lineTo(500, y);
                }
                for (int j = 0; j < 4; j++) {
                    float x = 60 + j * 140;
                    cs.moveTo(x, 600);
                    cs.lineTo(x, 510);
                }
                cs.stroke();
            }
            document.save(out);
            pdfBytes = out.toByteArray();
        }

        List<String> calledHints = new ArrayList<>();
        VisualLayoutParser stubVisual = new VisualLayoutParser() {
            @Override
            public String parseImage(byte[] imageBytes, String mimeType, String sceneHint) {
                calledHints.add(sceneHint);
                return "<table><tr><th>项目</th><th>标准</th></tr><tr><td>赌资较大</td><td>500元以上</td></tr></table>";
            }

            @Override
            public boolean isAvailable() {
                return true;
            }
        };

        LawDocParser parser = new LawDocParser(stubVisual, new LexGuardLlmProperties());
        String result = parser.parseToCleanText("guide.pdf", new ByteArrayInputStream(pdfBytes));

        assertThat(calledHints).hasSize(1);
        assertThat(calledHints.getFirst()).contains("PDF第2页").contains("表格");
        assertThat(result).contains("Article 1 Plain electronic text page");
        assertThat(result).contains("【表格记录】项目：赌资较大 | 标准：500元以上");
    }

    @Test
    void docxParserShouldStripPlainTextTocBlockWithoutSwallowingRealPreambleOrHeadings() throws IOException {
        byte[] constitutionDocx;
        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            String[] paras = {
                    "中华人民共和国宪法",
                    "（1982年12月4日通过，2018年3月11日第五次修正）",
                    "目 录",
                    "序 言",
                    "第一章 总 纲",
                    "第二章 公民的基本权利和义务",
                    "第三章 国家机构",
                    "第一节 全国人民代表大会",
                    "第四章 国旗、国歌、国徽、首都",
                    "序 言",
                    "中国是世界上历史最悠久的国家之一。本宪法以法律的形式确认了中国各族人民奋斗的成果。",
                    "第一章 总 纲",
                    "第一条 中华人民共和国是工人阶级领导的、以工农联盟为基础的人民民主专政的社会主义国家。",
                    "第二条 中华人民共和国的一切权力属于人民。"
            };
            for (String p : paras) {
                doc.createParagraph().createRun().setText(p);
            }
            doc.write(out);
            constitutionDocx = out.toByteArray();
        }

        LawDocParser parser = new LawDocParser();
        String parsed = parser.parseToCleanText("中华人民共和国宪法.docx", new ByteArrayInputStream(constitutionDocx));

        // 纯文本目录块中的章节列表必须被彻底剔除，正文中的真实“序 言”与“第一章 总 纲”必须完整保留
        assertThat(parsed)
                .doesNotContain("目 录")
                .doesNotContain("第二章 公民的基本权利和义务")
                .doesNotContain("第三章 国家机构")
                .doesNotContain("第四章 国旗、国歌、国徽、首都")
                .contains("序 言\n中国是世界上历史最悠久的国家之一")
                .contains("第一章 总 纲\n第一条");

        // 串联切片器：验证序言纯净无目录污染，第一条章节归属准确为“第一章 总纲”，失真率为 0%
        LawSplitReport report = splitter.split(
                "LAW_XF", "中华人民共和国宪法", "2018_v1", "STATUTE",
                "2018-03-11", "9999-12-31", parsed
        );
        assertThat(report.getArticleCount()).isEqualTo(3);
        assertThat(report.getCharLossRate()).isEqualTo(0.0);
        assertThat(report.getParents().get(0).getArticleNo()).isEqualTo("序言");
        assertThat(report.getParents().get(0).getFullText()).doesNotContain("第二章");
        assertThat(report.getParents().get(1).getArticleNo()).isEqualTo("第一条");
        assertThat(report.getParents().get(1).getChapterTitle()).isEqualTo("第一章 总纲");

        // 防误删验证：若“目 录”后无真正目录列表、紧接唯一标题“序 言”与正文，不得误吞该标题
        String noRealToc = "中华人民共和国宪法\n目 录\n序 言\n中国是世界上历史最悠久的国家之一。\n第一章 总 纲\n第一条 国体。";
        String kept = parser.parseToCleanText("short.txt", new ByteArrayInputStream(noRealToc.getBytes()));
        assertThat(kept).doesNotContain("目 录").contains("序 言\n中国是世界上历史最悠久的国家之一");
    }

    @Test
    void pdfAdaptiveHeaderFooterShouldPreserveCompactBodyAndStripTallRepeatedHeaders() throws IOException {
        LawDocParser parser = new LawDocParser();

        // 场景 1：紧凑排版无页眉 PDF（正文位于顶部 4% 与底部 96%，旧版写死 8% 会全部误砍）
        byte[] compactPdf;
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            String[] words = {"alpha", "beta", "gamma", "delta"};
            for (int i = 0; i < 4; i++) {
                PDPage page = new PDPage(); // LETTER 612x792
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 11);
                    // 顶部 ~4%（pdfY=760 -> yDirAdj≈32）
                    cs.beginText();
                    cs.newLineAtOffset(60, 760);
                    cs.showText("Top compact body line " + words[i] + ".");
                    cs.endText();
                    // 底部 ~96%（pdfY=30 -> yDirAdj≈762）
                    cs.beginText();
                    cs.newLineAtOffset(60, 30);
                    cs.showText("Bottom compact body line " + words[i] + ".");
                    cs.endText();
                }
            }
            doc.save(out);
            compactPdf = out.toByteArray();
        }

        String compactParsed = parser.parseToCleanText("compact.pdf", new ByteArrayInputStream(compactPdf));
        assertThat(compactParsed)
                .contains("Top compact body line alpha.")
                .contains("Bottom compact body line alpha.")
                .contains("Top compact body line delta.")
                .contains("Bottom compact body line delta.");

        // 场景 2：高页眉（位于 10.1%，超过旧版 8%）+ 变化页码页脚（位于 94.3%）的多页 PDF
        byte[] headerFooterPdf;
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (int i = 1; i <= 4; i++) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 11);
                    // 顶部 10.1%（pdfY=712 -> yDirAdj≈80）跨页重复高页眉
                    cs.beginText();
                    cs.newLineAtOffset(60, 712);
                    cs.showText("PUBLIC SECURITY LAW COMPENDIUM");
                    cs.endText();
                    // 正文主体
                    cs.beginText();
                    cs.newLineAtOffset(60, 500);
                    cs.showText("Substantive body sentence on section " + i + ".");
                    cs.endText();
                    // 底部 94.3%（pdfY=45 -> yDirAdj≈747）跨页变化页码页脚
                    cs.beginText();
                    cs.newLineAtOffset(60, 45);
                    cs.showText("Page " + i + " of 4");
                    cs.endText();
                }
            }
            doc.save(out);
            headerFooterPdf = out.toByteArray();
        }

        String cleanedPdf = parser.parseToCleanText("with_headers.pdf", new ByteArrayInputStream(headerFooterPdf));
        assertThat(cleanedPdf)
                .doesNotContain("PUBLIC SECURITY LAW COMPENDIUM")
                .doesNotContain("Page 1 of 4")
                .doesNotContain("Page 4 of 4")
                .contains("Substantive body sentence on section 1.")
                .contains("Substantive body sentence on section 4.");
    }

    @Test
    void pdfVisualParserShouldParseAllPagesConcurrentlyWithRetryAndExplicitFailureReport() throws IOException {
        // 构造 24 页（超过原 20 页限制）全部带表格框线的 PDF，验证：
        // 1) 100% 全页解析绝不截断（24 页全处理）；
        // 2) 第 3 页首次失败后自动重试 1 次并成功；
        // 3) 第 10 页连续失败后显式出现在 visualFailedLocations 中，绝不静默丢页！
        byte[] pdf24Pages;
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (int p = 1; p <= 24; p++) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    for (int i = 0; i < 4; i++) {
                        float y = 600 - i * 30;
                        cs.moveTo(60, y);
                        cs.lineTo(500, y);
                    }
                    for (int j = 0; j < 4; j++) {
                        float x = 60 + j * 140;
                        cs.moveTo(x, 600);
                        cs.lineTo(x, 510);
                    }
                    cs.stroke();
                }
            }
            doc.save(out);
            pdf24Pages = out.toByteArray();
        }

        ConcurrentHashMap<String, AtomicInteger> attemptsByHint = new ConcurrentHashMap<>();
        VisualLayoutParser stubVisual = new VisualLayoutParser() {
            @Override
            public String parseImage(byte[] imageBytes, String mimeType, String sceneHint) {
                int attempt = attemptsByHint.computeIfAbsent(sceneHint, k -> new AtomicInteger()).incrementAndGet();
                if (sceneHint.contains("PDF第3页") && attempt == 1) {
                    return ""; // 模拟首次瞬时超时，验证自动重试
                }
                if (sceneHint.contains("PDF第10页")) {
                    return ""; // 模拟重试后仍失败，验证显式上报失败页
                }
                return "第" + sceneHint + "视觉正文已还原。";
            }

            @Override
            public boolean isAvailable() {
                return true;
            }
        };

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            LexGuardLlmProperties props = new LexGuardLlmProperties();
            props.setVisualPageMaxRetries(1);
            LawDocParser parser = new LawDocParser(stubVisual, props, pool);

            LawDocParser.ParseOutcome outcome = parser.parseWithDiagnostics("big_24p.pdf", new ByteArrayInputStream(pdf24Pages));

            // 全部 24 页均被处理：23 页成功（含第 3 页重试成功），第 10 页显式上报失败（共尝试 2 次）
            assertThat(attemptsByHint).hasSize(24);
            assertThat(outcome.visualParsedCount()).isEqualTo(23);
            assertThat(outcome.visualFailedLocations()).containsExactly("PDF第10页");
            assertThat(outcome.cleanText()).contains("PDF第3页").contains("PDF第24页");
            assertThat(attemptsByHint.entrySet().stream()
                    .filter(e -> e.getKey().contains("PDF第3页"))
                    .findFirst().orElseThrow().getValue().get()).isEqualTo(2);
            assertThat(attemptsByHint.entrySet().stream()
                    .filter(e -> e.getKey().contains("PDF第10页"))
                    .findFirst().orElseThrow().getValue().get()).isEqualTo(2);
        } finally {
            pool.shutdownNow();
        }
    }
}
