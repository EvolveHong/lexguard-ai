package com.lexguard.biz.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class InquestBizServiceTest {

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
