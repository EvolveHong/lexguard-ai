package com.lexguard.ai;

import com.lexguard.ai.service.EvidenceLocateService;
import com.lexguard.common.model.NoteQaVo;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AiPipelineCoreTest {

    private final EvidenceLocateService locateService = new EvidenceLocateService();

    @Test
    void evidenceLocateShouldCoverL1ExactL15NormalizedAndL2SlidingEdit() {
        List<NoteQaVo> lines = List.of(
                NoteQaVo.builder().qaId("QA_01").seqNo(0).qaRole("Q")
                        .plainText("问：2026年7月15日晚你在哪里？").build(),
                NoteQaVo.builder().qaId("QA_02").seqNo(1).qaRole("A")
                        .plainText("答：我在城东棋牌室组织了5个人打牌，收了 赌咨 3万余元。").build()
        );

        var l1 = locateService.locate("QA_02", "城东棋牌室", lines);
        assertThat(l1.locateFlg()).isEqualTo(1);
        assertThat(l1.level()).isEqualTo("L1_EXACT");
        assertThat(lines.get(1).getPlainText().substring(l1.startOffset(), l1.endOffset())).isEqualTo("城东棋牌室");

        var l15 = locateService.locate("QA_02", "赌咨3万余元", lines);
        assertThat(l15.locateFlg()).isEqualTo(1);
        assertThat(l15.level()).isEqualTo("L1_5_NORMALIZED");
        assertThat(lines.get(1).getPlainText().substring(l15.startOffset(), l15.endOffset())).isEqualTo("赌咨 3万余元");

        var l2 = locateService.locate("QA_01", "我在城东棋牌室组织了5个人玩牌", lines);
        assertThat(l2.locateFlg()).isEqualTo(1);
        assertThat(l2.qaId()).isEqualTo("QA_02");
        assertThat(l2.level()).isEqualTo("L2_SLIDING_EDIT");
    }
}
