package com.lexguard.server;

import com.lexguard.common.model.NoteQaVo;
import com.lexguard.server.service.CaseGraphService;
import com.lexguard.server.service.EvidenceLocateService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class Stage4CoreLogicTest {

    private final EvidenceLocateService locateService = new EvidenceLocateService();

    @Test
    void evidenceLocateShouldCoverL1ExactL15NormalizedAndL2SlidingEdit() {
        List<NoteQaVo> lines = List.of(
                NoteQaVo.builder().qaId("QA_01").seqNo(0).qaRole("Q")
                        .plainText("问：2026年7月15日晚你在哪里？").build(),
                NoteQaVo.builder().qaId("QA_02").seqNo(1).qaRole("A")
                        .plainText("答：我在城东棋牌室组织了5个人打牌，收了 赌咨 3万余元。").build()
        );

        // L1 精确匹配
        var l1 = locateService.locate("QA_02", "城东棋牌室", lines);
        assertThat(l1.locateFlg()).isEqualTo(1);
        assertThat(l1.level()).isEqualTo("L1_EXACT");
        assertThat(lines.get(1).getPlainText().substring(l1.startOffset(), l1.endOffset())).isEqualTo("城东棋牌室");

        // L1.5 归一化匹配（模型省略空格）
        var l15 = locateService.locate("QA_02", "赌咨3万余元", lines);
        assertThat(l15.locateFlg()).isEqualTo(1);
        assertThat(l15.level()).isEqualTo("L1_5_NORMALIZED");
        assertThat(lines.get(1).getPlainText().substring(l15.startOffset(), l15.endOffset())).isEqualTo("赌咨 3万余元");

        // L2 滑窗编辑距离（模型同时标错 qaId 且多改了一个字）
        var l2 = locateService.locate("QA_01", "我在城东棋牌室组织了5个人玩牌", lines);
        assertThat(l2.locateFlg()).isEqualTo(1);
        assertThat(l2.qaId()).isEqualTo("QA_02");
        assertThat(l2.level()).isEqualTo("L2_SLIDING_EDIT");
    }

    @Test
    void graphEntityKeyShouldMergeRealIdAcrossCasesAndIsolateUnverifiedSameName() {
        // L1 实名身份证跨案全局唯一合并
        String k1 = CaseGraphService.buildEntityKey("C001", "张某", "PERSON", "330102199001011234");
        String k2 = CaseGraphService.buildEntityKey("C002", "张某", "PERSON", "330102199001011234");
        assertThat(k1).isEqualTo(k2).startsWith("ID_");

        // L2 无证件号同名“张伟”严格案间隔离，绝不造假团伙
        String zhangWeiC1 = CaseGraphService.buildEntityKey("C001", "张伟", "PERSON", "");
        String zhangWeiC2 = CaseGraphService.buildEntityKey("C002", "张伟", "PERSON", "");
        assertThat(zhangWeiC1).isNotEqualTo(zhangWeiC2);
        assertThat(zhangWeiC1).startsWith("CASE_C001_");
        assertThat(zhangWeiC2).startsWith("CASE_C002_");
    }
}
