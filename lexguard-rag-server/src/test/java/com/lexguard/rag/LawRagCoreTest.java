package com.lexguard.rag;

import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lexguard.rag.client.BailianQueryRewriteClient;
import com.lexguard.rag.client.LawDocTypeClassifier;
import com.lexguard.rag.client.VisualLayoutParser;
import com.lexguard.rag.config.LexGuardLlmProperties;
import com.lexguard.rag.entity.LawDocEntity;
import com.lexguard.rag.model.LawCitationVerifyResult;
import com.lexguard.rag.model.LawParentChunk;
import com.lexguard.rag.model.LawSearchHit;
import com.lexguard.rag.model.LawSplitReport;
import com.lexguard.rag.service.HtmlTableFlattener;
import com.lexguard.rag.service.LawCitationVerifier;
import com.lexguard.rag.service.LawDocParser;
import com.lexguard.rag.service.LawHybridSearchService;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 法律垂直 RAG 核心引擎离线单元测试套件：
 * 覆盖中文/阿拉伯条号解析、多策略父子切片、表格跨页展平、DOCX/PDF 三级漏斗解析与动态去页眉页脚、
 * 文档类型首中尾抽样与指纹降级路由、查询意图改写解析、Self-Query 法典边界对齐、加权 RRF 以及引用防幻觉反查校验。
 */
class LawRagCoreTest {

    private final LawParentChildSplitter splitter = new LawParentChildSplitter();
    private final LawCitationVerifier verifier = new LawCitationVerifier();

    /** 验证中文与阿拉伯数字条号（含“之X”附条）序号解析及阿拉伯条号成文法无漏条切片 */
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

    /** 验证条文内交叉引用（“第X条的规定”）防误切、漏条精准审计以及长列举条文冒号导语/章节前缀注入 */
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

    /** 验证动词开头条文不被误吞、章/节级联拼接与跨章清空旧节，以及拉宽空格标题规范化 */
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

    /** 验证多列举长法条按 450 字贪心攒批防碎片化，以及单款不加“第1款：”与多款显式标款号的区分规则 */
    @Test
    void splitterShouldPackEnumeratedItemsAndDistinguishSingleVsMultiClauseWithoutFragmentation() {
        // 1. 真实全量《治安管理处罚法》第139条（559字，第1款含14项 + 第2款）：应贪心攒批为 3 个饱满子块，而非 15~16 个碎片
        String art139 = """
                第五章 执法监督
                第一百三十九条 人民警察办理治安案件，有下列行为之一的，依法给予处分；构成犯罪的，依法追究刑事责任：
                （一）刑讯逼供、体罚、打骂、虐待、侮辱他人的；
                （二）超过询问查证的时间限制人身自由的；
                （三）不执行罚款决定与罚款收缴分离制度或者不按规定将罚没的财物上缴国库或者依法处理的；
                （四）私分、侵占、挪用、故意损毁所收缴、追缴、扣押的财物的；
                （五）违反规定使用或者不及时返还被侵害人财物的；
                （六）违反规定不及时退还保证金的；
                （七）利用职务上的便利收受他人财物或者谋取其他利益的；
                （八）当场收缴罚款不出具专用票据或者不如实填写罚款数额的；
                （九）接到要求制止违反治安管理行为的报警后，不及时出警的；
                （十）在查处违反治安管理活动时，为违法犯罪行为人通风报信的；
                （十一）泄露办理治安案件过程中的工作秘密或者其他依法应当保密的信息的；
                （十二）将在办理治安案件过程中获得的个人信息，依法提取、采集的相关信息、样本用于与治安管理、查处犯罪无关的用途，或者出售、提供给其他单位或者个人的；
                （十三）剪接、删改、损毁、丢失办理治安案件的同步录音录像资料的；
                （十四）有徇私舞弊、玩忽职守、滥用职权，不依法履行法定职责的其他情形的。
                办理治安案件的公安机关有前款所列行为的，对负有责任的领导人员和直接责任人员，依法给予处分。
                """;

        LawSplitReport r139 = splitter.split(
                "DEMO_CLAUSE", "治安管理处罚法", "2026_v1", "STATUTE",
                "2026-01-01", "9999-12-31", art139
        );
        // 第 1 款 14 项总长 ~510 字（在 450+80 短尾回并上限内）自然收敛为 1~2 块 + 第 2 款 1 块，绝不碎成 15~16 块
        assertThat(r139.getChildren().size()).isBetween(2, 3);
        assertThat(r139.getChildren().getFirst().getText())
                .startsWith("《治安管理处罚法》第五章 执法监督 第一百三十九条 第1款：人民警察办理治安案件")
                .contains("（一）刑讯逼供")
                .doesNotContain("第一百三十九条 第1款：第一百三十九条");
        assertThat(r139.getChildren().getLast().getText())
                .startsWith("《治安管理处罚法》第五章 执法监督 第一百三十九条 第2款：办理治安案件的公安机关有前款所列行为的");

        // 1b. 超 700 字长列举款（16 项较长行为）：应按 450 字贪心攒成 2~3 批，且每一批顶部均自动携带 1 次冒号导语
        StringBuilder megaEnum = new StringBuilder("第五章 执法监督\n第一百四十条 人民警察有下列严重违纪情形之一的，依法给予开除处分：\n");
        String[] cnIdx = {"一", "二", "三", "四", "五", "六", "七", "八", "九", "十", "十一", "十二", "十三", "十四", "十五", "十六"};
        for (String idx : cnIdx) {
            megaEnum.append("（").append(idx).append("）违反法定办案程序并在案件调查取证过程中弄虚作假造成严重后果第")
                    .append(idx).append("项情形的；\n");
        }
        megaEnum.append("有关单位负责人授意实施前款行为的，一并追究法律责任。");
        LawSplitReport rMega = splitter.split(
                "DEMO_MEGA_ENUM", "示例监督法", "v1", "STATUTE",
                "2026-01-01", "9999-12-31", megaEnum.toString()
        );
        assertThat(rMega.getChildren().size()).isBetween(3, 4);
        assertThat(rMega.getChildren().subList(0, rMega.getChildren().size() - 1)).allSatisfy(c ->
                assertThat(c.getText())
                        .startsWith("《示例监督法》第五章 执法监督 第一百四十条 第1款：人民警察有下列严重违纪情形之一的，依法给予开除处分：")
        );
        assertThat(rMega.getChildren().getLast().getText())
                .startsWith("《示例监督法》第五章 执法监督 第一百四十条 第2款：有关单位负责人授意实施前款行为的");

        // 2. 真实《宪法》第62条（单款 16 个超短职权项，约 490 字）：应收敛为 1~2 个饱满子块，绝不拆成 16 个 70 字碎片，且单款不加冗余“第1款：”
        String art62 = """
                第三章 国家机构
                第一节 全国人民代表大会
                第六十二条 全国人民代表大会行使下列职权：
                （一）修改宪法；
                （二）监督宪法的实施；
                （三）制定和修改刑事、民事、国家机构的和其他的基本法律；
                （四）选举中华人民共和国主席、副主席；
                （五）根据中华人民共和国主席的提名，决定国务院总理的人选；根据国务院总理的提名，决定国务院副总理、国务委员、各部部长、各委员会主任、审计长、秘书长的人选；
                （六）选举中央军事委员会主席；根据中央军事委员会主席的提名，决定中央军事委员会其他组成人员的人选；
                （七）选举国家监察委员会主任；
                （八）选举最高人民法院院长；
                （九）选举最高人民检察院检察长；
                （十）审查和批准国民经济和社会发展计划和计划执行情况的报告；
                （十一）审查和批准国家的预算和预算执行情况的报告；
                （十二）改变或者撤销全国人民代表大会常务委员会不适当的决定；
                （十三）批准省、自治区和直辖市的建置；
                （十四）决定特别行政区的设立及其制度；
                （十五）决定战争和和平的问题；
                （十六）应当由最高国家权力机关行使的其他职权。
                """;
        LawSplitReport r62 = splitter.split(
                "LAW_XF", "中华人民共和国宪法", "2018_v1", "STATUTE",
                "2018-03-11", "9999-12-31", art62
        );
        assertThat(r62.getChildren().size()).isBetween(1, 2);
        assertThat(r62.getChildren()).allSatisfy(c -> {
            assertThat(c.getText()).contains("全国人民代表大会行使下列职权：");
            assertThat(c.getText()).doesNotContain("第1款：");
            assertThat(c.getText().length()).isGreaterThanOrEqualTo(150);
        });

        // 3. 长列举项（每项 ~240 字）：贪心攒批放不下第二项时自然退化为 1 项 1 块，每块自带冒号导语
        String longEnumArticle = "第一章 总则\n第十条 存在下列重大情形之一的，依法从重处罚：\n"
                + "（一）" + "组织多人实施跨区域违法活动并造成恶劣社会影响的，".repeat(10) + "应当依法严惩；\n"
                + "（二）" + "利用未成年人或者在校学生从事违法犯罪活动的，".repeat(10) + "应当依法严惩；\n"
                + "（三）" + "暴力抗拒执法或者毁灭重要电子证据材料的，".repeat(10) + "应当依法严惩。";
        LawSplitReport rLongEnum = splitter.split(
                "DEMO_LONG_ENUM", "示例法规", "v1", "STATUTE",
                "2026-01-01", "9999-12-31", longEnumArticle
        );
        assertThat(rLongEnum.getChildren()).hasSize(3);
        assertThat(rLongEnum.getChildren()).allSatisfy(c ->
                assertThat(c.getText()).contains("存在下列重大情形之一的，依法从重处罚：").doesNotContain("第1款：")
        );
    }

    /** 验证服务端法条引用精确反查通过与幻觉拦截，同时校验 BM25 Query Expansion 三路布尔构造逻辑 */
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

        // 覆盖 2026 新版法条典型真实引用形态：带版本/生效日期括号头部、省略号节选、阿拉伯条号简称均须通过；错条号/错法典须拦截
        LawSearchHit hit2026 = LawSearchHit.builder()
                .parentId("LAW_ZAGL_CF_2026_v3_ART82")
                .lawCode("LAW_ZAGL_CF")
                .lawName("中华人民共和国治安管理处罚法")
                .version("2026_v3")
                .articleNo("第八十二条")
                .fullText("第八十二条 以营利为目的，为赌博提供条件的，或者参与赌博赌资较大的，处五日以下拘留或者一千元以下罚款；情节严重的，处十日以上十五日以下拘留，并处一千元以上五千元以下罚款。")
                .build();
        assertThat(verifier.verify(
                "《中华人民共和国治安管理处罚法》（2026_v3，生效日期：2026-01-01）第八十二条：以营利为目的，为赌博提供条件的……处十日以上十五日以下拘留，并处一千元以上五千元以下罚款。",
                List.of(hit2026)).isVerified()).isTrue();
        assertThat(verifier.verify("《治安管理处罚法》第82条", List.of(hit2026)).isVerified()).isTrue();
        // 旧法错条号（第七十条冒充第八十二条）与张冠李戴法名（刑法冒充治安管理处罚法）必须拦截防幻觉
        assertThat(verifier.verify(
                "《中华人民共和国治安管理处罚法》第七十条：以营利为目的，为赌博提供条件的",
                List.of(hit2026)).isVerified()).isFalse();
        assertThat(verifier.verify(
                "《中华人民共和国刑法》第八十二条：以营利为目的，为赌博提供条件的",
                List.of(hit2026)).isVerified()).isFalse();

        // 验证 BM25 Query Expansion：改写与原问句不同且含关键词时，三路并列保留 rawQuery 防改写丢词；相同且无关键词时退化为单 match
        Query expanded = LawHybridSearchService.buildBm25MustQuery(
                "刑事诉讼法292条怎么理解",
                "刑事诉讼法第二百九十二条的含义与解释",
                List.of("刑事诉讼法", "第二百九十二条")
        );
        assertThat(expanded.isBool()).isTrue();
        assertThat(expanded.bool().should()).hasSize(3);
        assertThat(expanded.bool().should().get(0).match().query().stringValue()).isEqualTo("刑事诉讼法第二百九十二条的含义与解释");
        assertThat(expanded.bool().should().get(0).match().boost()).isEqualTo(1.0f);
        assertThat(expanded.bool().should().get(1).match().query().stringValue()).isEqualTo("刑事诉讼法292条怎么理解");
        assertThat(expanded.bool().should().get(1).match().boost()).isEqualTo(1.0f);
        assertThat(expanded.bool().should().get(2).match().query().stringValue()).isEqualTo("刑事诉讼法 第二百九十二条");
        assertThat(expanded.bool().should().get(2).match().boost()).isEqualTo(2.0f);
        assertThat(expanded.bool().minimumShouldMatch()).isEqualTo("1");

        Query sameNoKw = LawHybridSearchService.buildBm25MustQuery("刑事诉讼法292条", "刑事诉讼法292条", List.of());
        assertThat(sameNoKw.isMatch()).isTrue();

        Query sameWithKw = LawHybridSearchService.buildBm25MustQuery("赌博", " 赌博 ", List.of("提供条件"));
        assertThat(sameWithKw.isBool()).isTrue();
        assertThat(sameWithKw.bool().should()).hasSize(2);
    }

    /** 验证查询改写 JSON 解析：围栏剥离、ARTICLE_LOOKUP/FACT_SEARCH 意图硬边界隔离及旧格式向后兼容 */
    @Test
    void queryRewriteResponseParserShouldHandleIntentRoutingAndBackwardCompatibility() throws Exception {
        ObjectMapper mapper = new ObjectMapper();

        BailianQueryRewriteClient.RewriteResult lookup = BailianQueryRewriteClient.parseResponse(
                "刑事诉讼法292条怎么理解",
                "```json\n{\"queryType\":\"ARTICLE_LOOKUP\",\"targetLawName\":\"《刑事诉讼法》\",\"targetArticleNo\":\"第二百九十二条\",\"rewrittenQuery\":\"刑事诉讼法第二百九十二条的含义与解释\",\"keywords\":[\"刑事诉讼法\",\"第二百九十二条\",\" \"]}\n```",
                mapper
        );
        assertThat(lookup.queryType()).isEqualTo(BailianQueryRewriteClient.QUERY_TYPE_ARTICLE_LOOKUP);
        assertThat(lookup.targetLawName()).isEqualTo("刑事诉讼法");
        assertThat(lookup.targetArticleNo()).isEqualTo("第二百九十二条");
        assertThat(lookup.rewrittenQuery()).isEqualTo("刑事诉讼法第二百九十二条的含义与解释");
        assertThat(lookup.keywords()).containsExactly("刑事诉讼法", "第二百九十二条");

        // FACT_SEARCH 即使模型意外填了法名/条号，也必须强制置空防止跨法典漏召回
        BailianQueryRewriteClient.RewriteResult factWithAccidentalLaw = BailianQueryRewriteClient.parseResponse(
                "治安管理处罚法里打牌抽水怎么罚",
                "{\"queryType\":\"FACT_SEARCH\",\"targetLawName\":\"治安管理处罚法\",\"targetArticleNo\":\"第八十二条\",\"rewrittenQuery\":\"为赌博提供条件与抽头渔利\",\"keywords\":[\"赌博\",\"抽头渔利\"]}",
                mapper
        );
        assertThat(factWithAccidentalLaw.queryType()).isEqualTo(BailianQueryRewriteClient.QUERY_TYPE_FACT_SEARCH);
        assertThat(factWithAccidentalLaw.targetLawName()).isEmpty();
        assertThat(factWithAccidentalLaw.targetArticleNo()).isEmpty();

        BailianQueryRewriteClient.RewriteResult legacyWithoutType = BailianQueryRewriteClient.parseResponse(
                "打牌抽水怎么罚",
                "{\"rewrittenQuery\":\"为赌博提供条件与抽头渔利\",\"keywords\":[\"赌博\",\"抽头渔利\"]}",
                mapper
        );
        assertThat(legacyWithoutType.queryType()).isEqualTo(BailianQueryRewriteClient.QUERY_TYPE_FACT_SEARCH);
        assertThat(legacyWithoutType.targetLawName()).isEmpty();
        assertThat(legacyWithoutType.rewrittenQuery()).isEqualTo("为赌博提供条件与抽头渔利");

        BailianQueryRewriteClient.RewriteResult blankRewrite = BailianQueryRewriteClient.parseResponse(
                "刑法312条什么意思",
                "{\"queryType\":\"article_lookup\",\"rewrittenQuery\":\"   \",\"keywords\":[]}",
                mapper
        );
        assertThat(blankRewrite.queryType()).isEqualTo(BailianQueryRewriteClient.QUERY_TYPE_ARTICLE_LOOKUP);
        assertThat(blankRewrite.rewrittenQuery()).isEqualTo("刑法312条什么意思");
    }

    /** 验证 Self-Query 3 条中文法名边界规则：未收录短路、书名号引用单行解释保留以及近名法典严格隔离 */
    @Test
    void selfQueryCatalogMatcherShouldIsolateSiblingCodesAndKeepInterpretations() {
        LawDocEntity xingfa = docEntity("LAW_XINGFA", "中华人民共和国刑法");
        LawDocEntity xingfaAmend = docEntity("LAW_XINGFA_A11", "中华人民共和国刑法修正案（十一）");
        LawDocEntity xianfa = docEntity("LAW_XIANFA", "中华人民共和国宪法");
        LawDocEntity xsssf = docEntity("LAW_XSSSF", "中华人民共和国刑事诉讼法");
        LawDocEntity xsssfExp = docEntity("LAW_XSSSF_292_EXP",
                "全国人民代表大会常务委员会关于《中华人民共和国刑事诉讼法》第二百九十二条的解释");
        LawDocEntity hetongfa = docEntity("LAW_HTF", "中华人民共和国合同法");
        LawDocEntity laodongHetongfa = docEntity("LAW_LDHTF", "中华人民共和国劳动合同法");

        // 未收录刑诉法时返回空列表（绝不误命中《刑法》）
        assertThat(LawHybridSearchService.matchLawCodesByCatalog("刑事诉讼法", List.of(xingfa, xianfa)))
                .isEmpty();

        // 已收录刑诉法及单行解释（含书名号内多余空格）时同时命中两者，且排除《刑法》
        LawDocEntity xsssfExpSpaced = docEntity("LAW_XSSSF_292_EXP",
                "全国人民代表大会常务委员会关于《中华人民共和国 刑事诉讼法》第二百九十二条的解释");
        assertThat(LawHybridSearchService.matchLawCodesByCatalog(
                "《中华人民共和国刑事诉讼法》", List.of(xingfa, xsssf, xsssfExpSpaced)))
                .containsExactly("LAW_XSSSF", "LAW_XSSSF_292_EXP");

        // 空白输入直接短路返回空结果，不触发任何 ES / Embedding 调用
        LawHybridSearchService emptyService = new LawHybridSearchService(null, null, null, null, null);
        assertThat(emptyService.search("   ", List.of(), 5, false).getResults()).isEmpty();

        // 查“刑法”命中刑法本体与修正案，绝不误中《刑事诉讼法》
        assertThat(LawHybridSearchService.matchLawCodesByCatalog(
                "刑法", List.of(xingfa, xingfaAmend, xsssf, xsssfExp)))
                .containsExactly("LAW_XINGFA", "LAW_XINGFA_A11");

        // 查“合同法”绝不误中“劳动合同法”
        assertThat(LawHybridSearchService.matchLawCodesByCatalog(
                "合同法", List.of(hetongfa, laodongHetongfa)))
                .containsExactly("LAW_HTF");
    }

    /** 验证加权 RRF 融合：精确条号直查路稳居首位、ARTICLE_LOOKUP 下 BM25 1.5x 提权与 FACT_SEARCH 等权行为 */
    @Test
    void weightedRrfAndExactArticleLaneShouldGuaranteeAdmissionAndBoostBm25ForLookup() {
        Map<String, Double> lookupScores = new HashMap<>();
        List<String> lookupTop = LawHybridSearchService.mergeTopParentIds(
                List.of("EXACT_ART_292"),
                Map.of("BM25_TOP1", 1),
                Map.of("KNN_TOP1", 1),
                true,
                lookupScores
        );
        // 精确直查条文保送第一位；且 ARTICLE_LOOKUP 下 BM25#1 (1.5/61) 应高于 kNN#1 (1.0/61)
        assertThat(lookupTop).containsExactly("EXACT_ART_292", "BM25_TOP1", "KNN_TOP1");
        assertThat(lookupScores.get("BM25_TOP1")).isGreaterThan(lookupScores.get("KNN_TOP1"));

        Map<String, Double> factScores = new HashMap<>();
        LawHybridSearchService.mergeTopParentIds(
                List.of(),
                Map.of("BM25_TOP1", 1),
                Map.of("KNN_TOP1", 1),
                false,
                factScores
        );
        assertThat(factScores.get("BM25_TOP1")).isEqualTo(factScores.get("KNN_TOP1"));
    }

    /** 构造目录匹配单元测试用的轻量 {@link LawDocEntity} 样例 */
    private static LawDocEntity docEntity(String code, String name) {
        LawDocEntity e = new LawDocEntity();
        e.setLawCode(code);
        e.setLawName(name);
        return e;
    }

    /** 验证《宪法》长序言及第一条前内容完整归入“题注与文首”（0 损耗）且超 2000 字时按通用上限自动续拆 */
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

        // 第一条前所有非章标题原文统一归入“题注与文首”（不删“序 言”也不硬猜名称），0 漏条，失真率 0%
        assertThat(r.getDocType()).isEqualTo("STATUTE");
        assertThat(r.getArticleCount()).isEqualTo(3);
        assertThat(r.getMissingArticleNos()).isEmpty();
        assertThat(r.getCharLossRate()).isEqualTo(0.0);

        LawParentChunk frontmatter = r.getParents().getFirst();
        assertThat(frontmatter.getArticleNo()).isEqualTo("题注与文首");
        assertThat(frontmatter.getArticleSeq()).isEqualTo(0.0);
        assertThat(frontmatter.getChapterTitle()).isEmpty();
        assertThat(frontmatter.getFullText())
                .contains("中华人民共和国宪法")
                .contains("1982年12月4日")
                .contains("序  言")
                .contains("具有最高的法律效力");

        assertThat(r.getChildren().getFirst().getText())
                .startsWith("《中华人民共和国宪法》题注与文首 ")
                .doesNotContain("第1款");

        // 超长前导区（>2000 字）统一遵循 2000/200 父块上限自动拆为 题注与文首 + 题注与文首(2)，绝不搞单法特调
        String longFrontmatter = "中华人民共和国示例法典\n序言\n"
                + "这是一段关于立法背景与历史沿革的完整论述，阐述国家法治建设的根本原则与制度基础。".repeat(75)
                + "\n第一章 总则\n第一条 示例正文。";
        LawSplitReport rLongFront = splitter.split(
                "LAW_LONG_FM", "示例法典", "v1", "STATUTE",
                "2026-01-01", "9999-12-31", longFrontmatter
        );
        assertThat(rLongFront.getParents().stream().filter(p -> p.getArticleNo().startsWith("题注与文首")).count())
                .isGreaterThanOrEqualTo(2);
        assertThat(rLongFront.getMissingArticleNos()).isEmpty();
        assertThat(rLongFront.getCharLossRate()).isEqualTo(0.0);
    }

    /** 验证裁判文书与执法指引不被正文引用的法条劫持，且公文 2 级标题栈继承上位路径防空壳父块 */
    @Test
    void caseAndGuidelineShouldNeverBeHijackedByQuotedLawArticles() {
        String judgment = """
                杭州市某区人民法院刑事判决书
                被告人张某，男，1990年出生，因涉嫌开设赌场罪于2026年7月被逮捕。
                经审理查明：2026年7月15日，被告人张某在城东棋牌室以营利为目的组织赌博并抽水3万余元。
                本院认为：被告人张某的行为已构成开设赌场罪。相关法律规定如下：
                被告人张某辩称其仅系朋友聚会娱乐，本院不予采纳。
                第三百零三条 以营利为目的，聚众赌博或者以赌博为业的，处三年以下有期徒刑、拘役或者管制，并处罚金。
                判决如下：被告人张某犯开设赌场罪，判处有期徒刑一年，并处罚金人民币二万元。
                """;

        LawSplitReport caseReport = splitter.split(
                "CASE_001", "张某开设赌场案判决书", "2026_v1", "CASE",
                "2026-08-01", "9999-12-31", judgment
        );
        // 绝不能被正文引用的“第三百零三条”劫持成成文法，也不能在“本院认为”中途被“被告人张某辩称”误切！
        assertThat(caseReport.getDocType()).isEqualTo("CASE");
        assertThat(caseReport.getMissingArticleNos()).isEmpty();
        assertThat(caseReport.getParents().stream().map(LawParentChunk::getArticleNo).toList())
                .containsExactly("文书首部与当事人", "经审理查明", "本院认为", "判决如下");
        assertThat(caseReport.getParents().get(2).getFullText())
                .contains("被告人张某辩称")
                .contains("第三百零三条");
        assertThat(caseReport.getCharLossRate()).isEqualTo(0.0);

        String guideline = """
                省公安厅关于办理赌博违法案件裁量指导意见
                一、赌博案件裁量标准
                （一）为赌博提供条件
                1. 情节较轻的，处五百元以下罚款。
                2. 情节一般的，处五日以下拘留或者一千元以下罚款。
                （二）赌资较大的认定标准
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
        assertThat(guideReport.getCharLossRate()).isEqualTo(0.0);
        // 严禁产出 9 字空壳容器父块，且子节必须继承完整“一、... / （一）...”上位路径
        assertThat(guideReport.getParents()).hasSize(4);
        assertThat(guideReport.getParents().get(1).getChapterTitle())
                .isEqualTo("一、赌博案件裁量标准 / （一）为赌博提供条件");
        assertThat(guideReport.getParents().get(1).getFullText())
                .contains("1. 情节较轻").contains("2. 情节一般");
        assertThat(guideReport.getParents().get(2).getChapterTitle())
                .isEqualTo("一、赌博案件裁量标准 / （二）赌资较大的认定标准");
        assertThat(guideReport.getParents().stream().map(LawParentChunk::getArticleNo).toList())
                .doesNotContain("第八十二条");
    }

    /** 验证司法解释按正式条文覆盖率自适应路由（仅偶发引条的批复自动走公文标题树切片） */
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

    /** 验证短文档全文保留及长序言文档首/中/尾行边界对齐分层采样能绕开序言直击中间正文并控住预算 */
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

    /** 验证全文 0ms 结构指纹提取与确定性降级分类器对 STATUTE/CASE/GUIDELINE/INTERPRETATION 四类文档的准确路由 */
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

    /** 验证 HTML 表格展平引擎还原多级表头/rowspan/colspan、自动缝合跨页断表并保留【图表说明】 */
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

    /** 验证 DOCX 解析按阅读顺序穿插提取段落与原生表格，并确定性还原 vMerge 纵向合并单元格 */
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

    /** 验证 PDF 逐页轻量矢量预检：纯电子文字页零成本直出，仅含表格框线页路由至视觉解析器 */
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

    /** 验证 DOCX/纯文本无样式目录块整块剥离（不误删正文真实序言/章节标题）及与切片器串联 0 失真 */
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

        // 串联切片器：验证目录已剥离、前置内容原样归入统一“题注与文首”、第一条归属“第一章 总纲”，失真率为 0%
        LawSplitReport report = splitter.split(
                "LAW_XF", "中华人民共和国宪法", "2018_v1", "STATUTE",
                "2018-03-11", "9999-12-31", parsed
        );
        assertThat(report.getArticleCount()).isEqualTo(3);
        assertThat(report.getCharLossRate()).isEqualTo(0.0);
        assertThat(report.getParents().get(0).getArticleNo()).isEqualTo("题注与文首");
        assertThat(report.getParents().get(0).getFullText())
                .contains("中华人民共和国宪法")
                .contains("序 言\n中国是世界上历史最悠久的国家之一")
                .doesNotContain("第二章");
        assertThat(report.getParents().get(1).getArticleNo()).isEqualTo("第一条");
        assertThat(report.getParents().get(1).getChapterTitle()).isEqualTo("第一章 总纲");

        // 防误删验证：若“目 录”后无真正目录列表、紧接唯一标题“序 言”与正文，不得误吞该标题
        String noRealToc = "中华人民共和国宪法\n目 录\n序 言\n中国是世界上历史最悠久的国家之一。\n第一章 总 纲\n第一条 国体。";
        String kept = parser.parseToCleanText("short.txt", new ByteArrayInputStream(noRealToc.getBytes()));
        assertThat(kept).doesNotContain("目 录").contains("序 言\n中国是世界上历史最悠久的国家之一");
    }

    /** 验证 PDF 动态跨页页眉页脚识别：紧凑排版边缘正文不被误砍，跨页重复高页眉与变化页码页脚精准剔除 */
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

    /** 验证 24 页全表 PDF 分批并发全量视觉解析（不截断）、失败自动重试与重试仍败页显式告警上报 */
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

    /** 验证通用递归字符贪心分块在散文/长判决/展平表格/短尾去重/纯顿号/英文空格/短首块及“之十”序数上的全场景边界行为 */
    @Test
    void recursiveCharacterPackingShouldProduceBalancedChunksWithoutTinyShardsAcrossGenres() {
        // 1. 多短段 + 长段混合散文（模拟宪法序言/前言等）：应贪心合并为均匀语义块，绝不出现二三十字孤立碎片
        String multiParaProse = String.join("\n",
                "示例法典名称",
                "（1982年通过，2018年修正，本段为完整括号题注说明。）",
                "第一小段仅有二十几个字的简短历史背景。",
                "第二小段也是三十多个字的过渡性陈述，单独切出来没有任何检索上下文价值。",
                "第三小段是一段较为详实的阐述，".repeat(20) + "结尾完整收束。",
                "第四小段继续阐述国家根本任务与法治建设原则，".repeat(16) + "确保依法行政。",
                "第五小段说明统一战线与民族团结及对外和平发展的基本方针，".repeat(6) + "共同繁荣进步。",
                "第六小段为最后一段简短结语，确立最高法律效力。"
        );
        List<String> proseChunks = LawParentChildSplitter.recursiveCharacterSplit(multiParaProse, 450, 80);
        assertThat(proseChunks.size()).isBetween(2, 4);
        assertThat(proseChunks).allSatisfy(c -> {
            assertThat(c.length()).isGreaterThanOrEqualTo(100);
            assertThat(c.length()).isLessThanOrEqualTo(530);
        });
        assertThat(proseChunks.getFirst()).contains("示例法典名称").contains("本段为完整括号题注说明。");

        // 2. 单段 900 字无换行的判决书长论述：应按中文句号递归切分并保留句尾完整，绝不拦腰斩断句子
        StringBuilder longJudgment = new StringBuilder();
        for (int i = 1; i <= 18; i++) {
            longJudgment.append("经依法审理查明第").append(i).append("项涉案事实，被告人在城东棋牌室组织多人赌博并抽头渔利共计人民币五千元整。");
        }
        List<String> judgmentChunks = LawParentChildSplitter.recursiveCharacterSplit(longJudgment.toString(), 450, 80);
        assertThat(judgmentChunks.size()).isGreaterThanOrEqualTo(2);
        assertThat(judgmentChunks).allSatisfy(c -> assertThat(c).endsWith("。"));

        // 3. 多行裁量表格展平记录：按行贪心攒批，绝不把单条【表格记录】劈成两半
        StringBuilder tableBlock = new StringBuilder();
        for (int i = 1; i <= 20; i++) {
            tableBlock.append("【表格记录】违法行为：情形").append(i)
                    .append(" | 裁量阶次：一般 | 处罚幅度：五日以下拘留或者一千元以下罚款\n");
        }
        List<String> tableChunks = LawParentChildSplitter.recursiveCharacterSplit(tableBlock.toString(), 450, 80);
        assertThat(tableChunks.size()).isBetween(2, 4);
        assertThat(tableChunks).allSatisfy(c -> {
            for (String line : c.split("\n")) {
                assertThat(line).startsWith("【表格记录】").endsWith("罚款");
            }
        });

        // 4. 末尾短尾回并回归验证：当最后一段 < overlap 且上一块末尾刚好带 overlap 片段时，回并绝不能把 overlap 片段重复拼两遍
        String overlapTailProbe = String.join("\n",
                "第一大段主体内容：".repeat(45) + "完。",
                "倒数第二段恰好五十来字的过渡承接段落用于触发前一块尾部保留为overlap。",
                "末尾极短结语仅十余字。"
        );
        List<String> mergedTailChunks = LawParentChildSplitter.recursiveCharacterSplit(overlapTailProbe, 450, 80);
        assertThat(mergedTailChunks).hasSize(1);
        String singleMerged = mergedTailChunks.getFirst();
        String overlapMarker = "倒数第二段恰好五十来字的过渡承接段落用于触发前一块尾部保留为overlap。";
        assertThat(singleMerged.indexOf(overlapMarker)).isEqualTo(singleMerged.lastIndexOf(overlapMarker));
        assertThat(singleMerged).endsWith("末尾极短结语仅十余字。");

        // 5. 纯顿号“、”连接的超长段（如《刑法》850字历次修正案题注，无句号逗号）：应按顿号优雅拆开并与首行短题名合并，绝不产出26字孤立题名也不腰斩书名
        StringBuilder dunhaoFrontmatter = new StringBuilder("中华人民共和国刑法\n（1979年7月1日通过 根据");
        for (int i = 1; i <= 20; i++) {
            dunhaoFrontmatter.append("20").append(String.format("%02d", i))
                    .append("年通过的《中华人民共和国刑法修正案（").append(i).append("）》");
            if (i < 20) {
                dunhaoFrontmatter.append("、");
            }
        }
        dunhaoFrontmatter.append("修正）");
        List<String> dunhaoChunks = LawParentChildSplitter.recursiveCharacterSplit(dunhaoFrontmatter.toString(), 450, 80);
        assertThat(dunhaoChunks).hasSize(2);
        assertThat(dunhaoChunks.getFirst())
                .startsWith("中华人民共和国刑法\n（1979年")
                .endsWith("、");
        assertThat(dunhaoChunks.getFirst().length()).isGreaterThan(200);

        // 6. 空格分隔英文长文：按空格切分必须完整保留词间空格，绝不因 .trim() 粘成无空格乱码，且块尾无多余空格
        String englishProse = "Article 1 Police officers shall enforce public security laws strictly and fairly in every case "
                .repeat(8).trim();
        List<String> enChunks = LawParentChildSplitter.recursiveCharacterSplit(englishProse, 300, 50);
        assertThat(enChunks.size()).isGreaterThanOrEqualTo(3);
        assertThat(enChunks).allSatisfy(c -> {
            assertThat(c).contains("Article 1 Police officers").doesNotContain("Article1Police");
            assertThat(c).isEqualTo(c.trim());
        });

        // 7. 首块对称极短保护：短标题 + 刚好满窗的 448 字长段，合并后 ≤530 字应吸纳在一起，不吐出 5 字孤立首块
        String tinyHeadPlusFull = "短标题名\n" + "甲".repeat(448) + "\n" + "后续正文段落补充说明内容。".repeat(20);
        List<String> headSafeChunks = LawParentChildSplitter.recursiveCharacterSplit(tinyHeadPlusFull, 450, 80);
        assertThat(headSafeChunks.getFirst()).startsWith("短标题名\n甲");
        assertThat(headSafeChunks.getFirst().length()).isGreaterThan(400);

        // 8. “之十”与“之一”序数绝不碰撞且严格单调递增
        double seqSub1 = LawParentChildSplitter.parseChineseArticleSeq("一百", "一");
        double seqSub9 = LawParentChildSplitter.parseChineseArticleSeq("一百", "九");
        double seqSub10 = LawParentChildSplitter.parseChineseArticleSeq("一百", "十");
        double seqSub11 = LawParentChildSplitter.parseChineseArticleSeq("一百", "十一");
        assertThat(seqSub1).isEqualTo(100.1);
        assertThat(seqSub9).isEqualTo(100.9);
        assertThat(seqSub10).isGreaterThan(seqSub9).isLessThan(101.0);
        assertThat(seqSub11).isGreaterThan(seqSub10).isLessThan(101.0);
    }

    /** 验证成文法 4 级编/分编栈、≤450 字多款短条不拆分、长条末短款回并、独立顶层附则及后置附件独立切分 */
    @Test
    void statuteShouldHandleSubPartsAppendicesShortClauseIntactnessAndPlainClausePacking() {
        String complexStatute = """
                第三编 合  同
                第二分编 典型合同
                第九章 买卖合同
                第一条 以营利为目的，为赌博提供条件的，或者参与赌博赌资较大的，处五日以下拘留或者一千元以下罚款。
                有前款行为，情节严重的，处十日以上十五日以下拘留，并处一千元以上五千元以下罚款。
                利用信息网络组织赌博的，从重处罚。
                第二条 %s
                %s
                有前两款行为且拒不改正的，依法从重处罚。
                附  则
                第三条 本法自2026年1月1日起施行。
                附 件 1：行政处罚裁量标准表
                【表格记录】违法行为：为赌博提供条件 | 裁量阶次：一般 | 处罚幅度：五日以下拘留
                【表格记录】违法行为：为赌博提供条件 | 裁量阶次：严重 | 处罚幅度：十日以上十五日以下拘留
                """.formatted(
                "经营主体应当履行安全审查与实名登记义务并建立日常巡查台账，".repeat(10) + "否则承担相应法律责任。",
                "监督检查机关应当进一步明确执法权限与程序保障措施并规范取证流程，".repeat(10) + "依法接受社会监督。"
        );

        LawSplitReport r = splitter.split(
                "LAW_COMPLEX", "示例法典", "2026_v1", "STATUTE",
                "2026-01-01", "9999-12-31", complexStatute
        );

        // 应产出 4 个父块：第一条、第二条、第三条（归属独立“附则”）、附件1（绝不被第三条吞并，也不触发漏条误报）
        assertThat(r.getArticleCount()).isEqualTo(4);
        assertThat(r.getMissingArticleNos()).isEmpty();
        assertThat(r.getCharLossRate()).isEqualTo(0.0);

        // 1. 支持《民法典》式 编 + 分编 4 级标题栈
        LawParentChunk art1 = r.getParents().getFirst();
        assertThat(art1.getPartTitle()).isEqualTo("第三编 合同 / 第二分编 典型合同");
        assertThat(art1.getChapterTitle()).isEqualTo("第九章 买卖合同");

        // 2. ≤450 字的 3 款短条必须保持 1 父 = 1 子，绝不把 20 字“有前款行为/从重处罚”和主语拆散
        var art1Children = r.getChildren().stream().filter(c -> c.getParentId().equals(art1.getParentId())).toList();
        assertThat(art1Children).hasSize(1);
        assertThat(art1Children.getFirst().getText())
                .contains("第三编 合同 / 第二分编 典型合同 第九章 买卖合同 第一条")
                .contains("有前款行为，情节严重的")
                .contains("利用信息网络组织赌博的，从重处罚");

        // 3. >450 字的多款法条，末尾仅 20 字“有前两款行为...”应自动并入第 2 款，绝不漂成无主语碎片
        LawParentChunk art2 = r.getParents().get(1);
        var art2Children = r.getChildren().stream().filter(c -> c.getParentId().equals(art2.getParentId())).toList();
        assertThat(art2Children).hasSize(2);
        assertThat(art2Children.get(1).getText())
                .contains("第2款：")
                .contains("第3款：有前两款行为且拒不改正的");

        // 4. 独立“附 则”位于顶层（清空前序编/分编）并更新 chapterTitle；“附件 1”独立成父块且子块绝不被错标成“第1款/第2款”
        LawParentChunk art3 = r.getParents().get(2);
        assertThat(art3.getPartTitle()).isEmpty();
        assertThat(art3.getChapterTitle()).isEqualTo("附则");
        assertThat(art3.getFullText()).doesNotContain("【表格记录】");

        LawParentChunk appendix = r.getParents().get(3);
        assertThat(appendix.getArticleNo()).isEqualTo("附件1");
        assertThat(appendix.getChapterTitle()).isEqualTo("附件1：行政处罚裁量标准表");
        var appendixChildren = r.getChildren().stream().filter(c -> c.getParentId().equals(appendix.getParentId())).toList();
        assertThat(appendixChildren).hasSize(1);
        assertThat(appendixChildren.getFirst().getText())
                .startsWith("《示例法典》附件1：行政处罚裁量标准表 【表格记录】")
                .doesNotContain("附件1：行政处罚裁量标准表 附件1")
                .doesNotContain("第1款");
    }

    /** 验证 PDF 断行缝合对标题/多行括号题注的保护、多编法典重复章名目录防中途误退出及超长判决书父块 2000 字封顶 */
    @Test
    void parserShouldProtectPdfHeadingsBalancedParensAndMultiPartPlainTocAndOversizedCaseParents() {
        LawDocParser parser = new LawDocParser();

        // 1. PDF 断行缝合：标题/序言/公文一级标题/闭合括号题注绝不与下段粘连，而法条折行应正常缝合
        String pdfBroken = """
                中华人民共和国宪法
                （1982年12月4日通过
                根据2018年3月11日修正案修正）
                序 言
                中国是世界上历史最悠久的国家之一。
                一、赌博案件裁量标准
                查处赌博案件应当坚持教育与处罚相结合原则。
                第一条 为了维护社会治安秩序，保障公共
                安全，保护公民合法权益。
                """;
        String stitched = parser.stitchBrokenLines(pdfBroken);
        List<String> lines = List.of(stitched.split("\n"));
        assertThat(lines).containsExactly(
                "中华人民共和国宪法",
                "（1982年12月4日通过根据2018年3月11日修正案修正）",
                "序 言",
                "中国是世界上历史最悠久的国家之一。",
                "一、赌博案件裁量标准",
                "查处赌博案件应当坚持教育与处罚相结合原则。",
                "第一条 为了维护社会治安秩序，保障公共安全，保护公民合法权益。"
        );

        // 2. 多编法典纯文本目录（含多编内重复的“第一章 一般规定”）：绝不在目录中途误退出
        List<String> multiPartToc = List.of(
                "中华人民共和国民法典",
                "目 录",
                "第一编 总则",
                "第一章 基本规定",
                "第二编 物权",
                "第一分编 通则",
                "第一章 一般规定",
                "第三编 合同",
                "第一分编 通则",
                "第一章 一般规定",
                "第一编 总则",
                "第一章 基本规定",
                "第一条 为了保护民事主体的合法权益，制定本法。"
        );
        List<String> stripped = LawDocParser.stripPlainTocBlocks(multiPartToc);
        assertThat(stripped).containsExactly(
                "中华人民共和国民法典",
                "第一编 总则",
                "第一章 基本规定",
                "第一条 为了保护民事主体的合法权益，制定本法。"
        );

        // 3. 超长万字判决书“经审理查明”必须受 MAX_PARENT_SIZE 封顶拆分，防撑爆大模型上下文
        String hugeJudgment = "杭州市中级人民法院刑事判决书\n经审理查明："
                + "被告人张某于2026年多次组织多人参与赌博并从中抽头渔利共计人民币五万元整。".repeat(160)
                + "\n判决如下：被告人张某犯开设赌场罪，判处有期徒刑三年。";
        LawSplitReport hugeCase = splitter.split(
                "CASE_HUGE", "特大赌博案判决书", "2026_v1", "CASE",
                "2026-09-01", "9999-12-31", hugeJudgment
        );
        assertThat(hugeCase.getParents()).allSatisfy(p ->
                assertThat(p.getFullText().length())
                        .isLessThanOrEqualTo(LawParentChildSplitter.PARENT_CHUNK_SIZE + LawParentChildSplitter.PARENT_CHUNK_OVERLAP)
        );
        assertThat(hugeCase.getParents().stream().filter(p -> p.getArticleNo().startsWith("经审理查明")).count())
                .isGreaterThanOrEqualTo(3);
        assertThat(hugeCase.getCharLossRate()).isEqualTo(0.0);
    }
}
