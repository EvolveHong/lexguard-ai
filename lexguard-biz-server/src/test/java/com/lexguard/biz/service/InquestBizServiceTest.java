package com.lexguard.biz.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 案件关键词检索匹配与笔录多关键词切分纯逻辑单元测试。
 *
 * <p>验证 {@link InquestBizService#matchesCaseKeyword} 的零硬编码通用 2-gram 缩略案名匹配准确度，
 * 以及 {@link NoteEsService#splitSearchTokens} 对中英文分隔符的词项拆解结果。
 */
class InquestBizServiceTest {

    /**
     * 验证三级案件匹配策略与笔录分词器：
     * <ul>
     *   <li>中文缩略案名（如“城西盗窃案”“王某盗窃案”“张某赌博案”）通过 2-gram 覆盖率精准命中目标案件且不误命中无关案件；</li>
     *   <li>案件编号直配与空白多词全命中（如“盗窃 电动车”）按预期工作；</li>
     *   <li>ES 笔录检索多关键词按空白/顿号/中文逗号拆分为保序去重词项列表。</li>
     * </ul>
     */
    @Test
    void matchesCaseKeywordShouldResolveAbbreviatedChineseCaseNamesGenerically() {
        String c001 = "C001 A330102202607150001 张某城东棋牌室组织赌博案 行政案件 赌博 城东派出所 张某 李某";
        String c002 = "C002 A330103202607180002 王某城西小区盗窃电动车案 刑事案件 盗窃 城西派出所 王某";

        // 中文缩略案名应准确命中目标案件，且不误命无关案件
        assertThat(InquestBizService.matchesCaseKeyword(c002, "城西盗窃案")).isTrue();
        assertThat(InquestBizService.matchesCaseKeyword(c001, "城西盗窃案")).isFalse();

        assertThat(InquestBizService.matchesCaseKeyword(c002, "王某盗窃案")).isTrue();
        assertThat(InquestBizService.matchesCaseKeyword(c001, "王某盗窃案")).isFalse();

        assertThat(InquestBizService.matchesCaseKeyword(c001, "张某赌博案")).isTrue();
        assertThat(InquestBizService.matchesCaseKeyword(c002, "张某赌博案")).isFalse();

        // 直接子串与空白多关键词
        assertThat(InquestBizService.matchesCaseKeyword(c002, "C002")).isTrue();
        assertThat(InquestBizService.matchesCaseKeyword(c002, "盗窃 电动车")).isTrue();
        assertThat(InquestBizService.matchesCaseKeyword(c001, "盗窃 电动车")).isFalse();

        // 笔录多关键词拆分
        assertThat(NoteEsService.splitSearchTokens("赌资 3万、5万，抽水"))
                .containsExactly("赌资", "3万", "5万", "抽水");
    }
}
