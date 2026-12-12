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
    void recallsImplicitFamilyHistoryWithVerifiedSubjectAndNoLexicalOverlap() throws Exception {
        String query = "他往年怎么过节";
        String ending = "陈默推门进屋。";
        when(mapper.visibleReleaseId(1L)).thenReturn(3L);
        String history = "清明那天陈默独自去城郊给已经过世的父母扫墓";
        when(mapper.anchors(eq(1L), eq(8), anyString(), anyString(), eq(2), eq(ending)))
                .thenReturn(List.of(new Anchor(3, "陈默", 2)));
        var passage = new PublishedPassageRecall.Passage(0, 0, 3, 1, 5, 5, 9, 1, 0, history.length(), history);
        SemanticPassageIndex semantic = (work, cutoff, enhanced) -> {
            assertThat(enhanced).isEqualTo("陈默\n" + query);
            return new SemanticPassageIndex.Result(
                    new PublishedPassageRecall.SemanticSummary("active", "test:vector", 1, 0, enhanced),
                    List.of(new SemanticPassageIndex.Candidate(passage, 0.912345678)));
        };
        ObjectMapper json = new ObjectMapper();
        var hybrid = new PublishedPassageRetriever(mapper, json, semantic);
        var result = hybrid.retrieveForGeneration(1, 9, query, List.of(), ending);
        org.mockito.Mockito.verify(mapper).searchTop(eq(1L), eq(9), anyString(), anyString(), eq(20));
        org.mockito.Mockito.verify(mapper).continuity(eq(1L), eq(8), eq(3L), anyString(), anyString(),
                eq(ending), eq("[]"), eq(20));
        assertThat(result.query()).isEqualTo(query);
        assertThat(result.top5()).singleElement().satisfies(hit -> {
            assertThat(hit.rank()).isOne();
            assertThat(hit.text()).isEqualTo(history);
            assertThat(hit.channels().semanticSimilarity().toPlainString()).isEqualTo("0.912346");
            assertThat(hit.citedText()).isEqualTo("第5章第1版：" + history);
        });
        var warm = new PublishedPassageRecall(result.strategy(), result.query(), result.top5(), result.continuity(),
                new PublishedPassageRecall.SemanticSummary("active", "test:vector", 1, 1, result.semantic().semanticQuery()));
        var fingerprint = new com.dugnan.moqi.chapter.brief.ChapterGenerationBriefFingerprint(json);
        assertThat(fingerprint.calculate("v4", null, result)).isEqualTo(fingerprint.calculate("v4", null, warm));
        assertThat(json.writeValueAsString(result))
                .isEqualTo(json.writeValueAsString(hybrid.retrieveForGeneration(1, 9, query, List.of(), ending)));
    }

    @Test
    void agreementOutranksEitherSingleChannelAndDegradedResultsPreserveLegacy() {
        when(mapper.visibleReleaseId(1L)).thenReturn(7L);
        Hit hit = new Hit(7, 1, 5, 3, 23, 1, 0, 2, "渡船", 6);
        when(mapper.searchTop(eq(1L), eq(5), anyString(), anyString(), eq(20))).thenReturn(List.of(hit));
        var agreed = new PublishedPassageRecall.Passage(0, 0, 7, 1, 5, 3, 23, 1, 0, 2, "渡船");
        var first = new PublishedPassageRecall.Passage(0, 0, 7, 1, 3, 2, 20, 1, 0, 2, "潮汐");
        var active = new SemanticPassageIndex.Result(
                new PublishedPassageRecall.SemanticSummary("active", "test:vector", 2, 0, "渡船"),
                List.of(new SemanticPassageIndex.Candidate(first, 1), new SemanticPassageIndex.Candidate(agreed, 0.9)));
        var hybrid = new PublishedPassageRetriever(mapper, new ObjectMapper(), (w, c, q) -> active);
        assertThat(hybrid.retrieve(1, 5, "渡船").top5()).extracting(PublishedPassageRecall.Passage::text)
                .containsExactly("渡船", "潮汐");
        var degraded = new SemanticPassageIndex.Result(
                new PublishedPassageRecall.SemanticSummary("degraded", "test:vector", 0, 0, "渡船"), List.of());
        var failed = new PublishedPassageRetriever(mapper, new ObjectMapper(), (w, c, q) -> degraded);
        assertThat(failed.retrieve(1, 5, "渡船")).isEqualTo(retriever.retrieve(1, 5, "渡船"));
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
