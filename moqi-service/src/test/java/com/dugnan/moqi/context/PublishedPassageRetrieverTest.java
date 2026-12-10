package com.dugnan.moqi.context;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import com.dugnan.moqi.release.mapper.PublishedPassageMapper;
import com.dugnan.moqi.release.mapper.PublishedPassageMapper.Anchor;
import com.dugnan.moqi.release.mapper.PublishedPassageMapper.Hit;

/**
 * @author dgn
 * @date 2026-12-10
 * @description 验证词组规范化、代词触发、人物称呼消歧及查询截点。
 */
class PublishedPassageRetrieverTest {

    private final PublishedPassageMapper mapper = mock(PublishedPassageMapper.class);
    private final PublishedPassageRetriever retriever = new PublishedPassageRetriever(mapper, new ObjectMapper());

    @Test
    void normalizesDistinctTermsAndBoundsUnicodeQuery() {
        assertThat(PublishedPassageRetriever.terms("怎么 ＡＢ 海港灯 海港"))
                .containsExactly("ab", "海港", "海港灯", "港灯");
        String query = "🗝".repeat(512);
        assertThat(retriever.retrieve(1, 3, query + "海港").query()).isEqualTo(query);
        verifyNoInteractions(mapper);
    }

    @Test
    void verifiesImplicitSubjectsInEarlierChaptersAndMergesNestedMentions() {
        String ending = "江程槐问。江程槐回答。";
        when(mapper.anchors(eq(1L), eq(3), anyString(), anyString(), eq(2), eq(ending)))
                .thenReturn(List.of(new Anchor(7, "江程槐", 3), new Anchor(7, "程槐", 2)));
        when(mapper.continuity(eq(1L), eq(3), eq(7L), eq("[\"江程槐\"]"), anyString(),
                eq(ending), eq("[]"), eq(5)))
                .thenReturn(List.of(new Hit(7, 1, 8, 2, 9, 1, 0, 6, "江程槐扶门。", 1)));
        var recall = retriever.retrieveForGeneration(1, 4, "他走了", List.of(), ending);
        assertThat(recall.continuity().basis()).isEqualTo("previous_ending_recurring_subjects");
        assertThat(recall.top5()).extracting(PublishedPassageRecall.Passage::rank).containsExactly(1);
        assertThat(retriever.retrieveForGeneration(1, 4, "其他事情", List.of(), ending).continuity()).isNull();
        assertThat(retriever.retrieveForGeneration(1, 1, "他走了", List.of(), ending).continuity()).isNull();
    }
}
