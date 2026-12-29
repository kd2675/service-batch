package com.service.batch.cron.reader;

import com.service.batch.cron.reader.NaverNewsBudget.Slot;
import com.service.batch.database.crawling.repository.NewsREP;
import com.service.batch.service.news.api.vo.NaverNewsApiItemVO;
import com.service.batch.utils.NaverApiUtil;
import com.service.batch.utils.NaverApiUtil.Sort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.StepExecution;
import org.springframework.beans.factory.ObjectProvider;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class NewsReaderTest {
    @Mock
    private NewsREP newsREP;
    @Mock
    private NaverApiUtil naverApiUtil;

    @Mock
    private NaverNewsBudget budget;
    @Mock
    private ObjectProvider<NewsCollectionCheckpoint> checkpoints;

    private static final LocalDateTime START = LocalDateTime.of(2027, 1, 25, 6, 0);
    private static final Slot SLOT = Slot.at(START).orElseThrow();
    private NewsReader newsReader;

    @BeforeEach
    void setUp() {
        newsReader = new NewsReader(newsREP, naverApiUtil, budget);
    }

    @Test
    void findsExistingLinksOnceAndReturnsOnlyNewLinks() {
        Set<String> candidates = Set.of("https://old", "https://new-1", "https://new-2");
        when(newsREP.findExistingLinks(argThat(links -> links.containsAll(candidates))))
                .thenReturn(List.of("https://old"));

        Set<String> result = newsReader.findNewLinks(candidates);

        assertThat(result).containsExactlyInAnyOrder("https://new-1", "https://new-2");
        verify(newsREP).findExistingLinks(argThat(links -> links.size() == 3 && links.containsAll(candidates)));
    }

    @Test
    void doesNotQueryWhenThereAreNoCandidates() {
        assertThat(newsReader.findNewLinks(Set.of())).isEmpty();
        verify(newsREP, never()).findExistingLinks(Set.of());
    }

    private static NaverNewsApiItemVO article(String link, String date) {
        return new NaverNewsApiItemVO("title", link, link, "content", date, null);
    }

    private static List<NaverNewsApiItemVO> page(String date) {
        var items = new ArrayList<NaverNewsApiItemVO>();
        for (int i = 0; i < 20; i++) items.add(article("https://item/" + i, date));
        return items;
    }

    @Test
    void queriesOnlyTheFiveNaverCollectionKeywords() {
        when(budget.reserve(eq(SLOT), eq(true), any())).thenReturn(true);
        newsReader.collectNaverNews(SLOT, START.minusHours(1), START);

        var keyword = ArgumentCaptor.forClass(String.class);
        verify(naverApiUtil, times(5)).news(keyword.capture(), eq(1), eq(Sort.SIM));
        assertThat(keyword.getAllValues()).containsExactly("속보", "이", "가", "다", "고");
        verifyNoMoreInteractions(naverApiUtil);
    }

    @Test
    void coversTheMissedWindowNormalizesTimeZoneAndDeduplicatesAcrossKeywords() {
        var dateSlot = Slot.at(START.minusDays(1)).orElseThrow();
        when(budget.reserve(eq(dateSlot), eq(true), any())).thenReturn(true);
        when(naverApiUtil.news(anyString(), eq(1), eq(Sort.DATE))).thenAnswer(invocation -> List.of(
                article("https://previous-slot", "Sat, 23 Jan 2027 20:45:00 +0000"),
                article("https://known", "Sun, 24 Jan 2027 05:48:00 +0900"),
                article("https://next-slot", "Sun, 24 Jan 2027 06:00:00 +0900"),
                article("https://recent", "Sun, 24 Jan 2027 05:59:00 +0900"),
                article("https://invalid", "unknown")));
        when(newsREP.findExistingLinks(argThat(links -> links.contains("https://known"))))
                .thenReturn(List.of("https://known"));

        var result = newsReader.collectNaverNews(dateSlot, dateSlot.start().minusMinutes(15), dateSlot.start());
        assertThat(result.complete()).isTrue();
        assertThat(result.items()).extracting(NaverNewsApiItemVO::getLink)
                .containsExactly("https://previous-slot", "https://recent");
        assertThat(result.items()).extracting(NaverNewsApiItemVO::getCategory).containsOnly("속보");
    }

    @Test
    void relevanceContinuesPastAnOldFullPageAndBreakingNewsKeepsPriority() {
        when(budget.reserve(eq(SLOT), anyBoolean(), any())).thenReturn(true);
        when(naverApiUtil.news(anyString(), eq(1), eq(Sort.SIM))).thenReturn(List.of());
        when(naverApiUtil.news("속보", 1, Sort.SIM)).thenReturn(page("Sun, 24 Jan 2027 10:20:00 +0900"));
        when(naverApiUtil.news("이", 1, Sort.SIM))
                .thenReturn(List.of(article("https://same", "Mon, 25 Jan 2027 05:58:00 +0900")));
        when(naverApiUtil.news("속보", 21, Sort.SIM)).thenReturn(List.of(
                article("https://new", "Mon, 25 Jan 2027 05:35:00 +0900"),
                article("https://same", "Mon, 25 Jan 2027 05:58:00 +0900")));

        var result = newsReader.collectNaverNews(SLOT, newsReader.scanStart(SLOT, START, null), START);

        assertThat(result.complete()).isFalse();
        assertThat(result.items()).extracting(NaverNewsApiItemVO::getLink)
                .containsExactly("https://new", "https://same");
        assertThat(result.items()).extracting(NaverNewsApiItemVO::getCategory).containsOnly("속보");
        var order = inOrder(naverApiUtil);
        order.verify(naverApiUtil, times(5)).news(anyString(), eq(1), eq(Sort.SIM));
        order.verify(naverApiUtil).news("속보", 21, Sort.SIM);
    }

    @Test
    void rotatesRelevancePagesThrough181AndStopsAtBudget() {
        for (int i = 0; i < 9; i++) {
            var slot = Slot.at(START.plusMinutes(5L * i)).orElseThrow();
            when(budget.reserve(eq(slot), eq(true), any())).thenReturn(true);
            when(budget.reserve(eq(slot), eq(false), any())).thenReturn(true, false);
            when(naverApiUtil.news(anyString(), anyInt(), eq(Sort.SIM)))
                    .thenReturn(page("Sun, 24 Jan 2027 10:20:00 +0900"));
            newsReader.collectNaverNews(slot, START.minusHours(1), START);
            verify(naverApiUtil, times(5)).news(anyString(), eq(1), eq(Sort.SIM));
            verify(naverApiUtil).news(anyString(), eq(21 + 20 * i), eq(Sort.SIM));
            verifyNoMoreInteractions(naverApiUtil);
            clearInvocations(naverApiUtil);
        }
    }

    @Test
    void avoidsMovingTheDateCheckpointWhenTheBudgetRunsOut() {
        var slot = Slot.at(START.minusDays(1)).orElseThrow();
        when(budget.reserve(eq(slot), eq(true), any())).thenReturn(true);
        when(naverApiUtil.news(anyString(), eq(1), eq(Sort.DATE)))
                .thenAnswer(invocation -> page("Sun, 24 Jan 2027 05:59:00 +0900"));
        var result = newsReader.collectNaverNews(slot, slot.start().minusMinutes(15), slot.start());
        assertThat(result.complete()).isFalse();
        verify(naverApiUtil, times(5)).news(anyString(), eq(1), eq(Sort.DATE));
        verifyNoMoreInteractions(naverApiUtil);
    }

    @Test
    void stopsBeforeNetworkWhenTheSharedReservationFails() {
        when(budget.reserve(eq(SLOT), eq(true), any())).thenThrow(new IllegalStateException("database unavailable"));
        assertThatThrownBy(() -> newsReader.collectNaverNews(SLOT, START.minusHours(1), START))
                .isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(naverApiUtil);
    }

    @Test
    void doesNotRetryOrCheckpointAFailedRequest() {
        var step = new StepExecution("insNewsStep", new JobExecution(1L));
        when(budget.claim(any(), any())).thenReturn(Optional.of(SLOT));
        when(budget.reserve(eq(SLOT), eq(true), any())).thenReturn(true);
        when(naverApiUtil.news("속보", 1, Sort.SIM)).thenThrow(new IllegalStateException("HTTP failure"));
        assertThatThrownBy(() -> newsReader.findNaverNewsApi(step, checkpoints))
                .isInstanceOf(IllegalStateException.class).hasMessage("HTTP failure");
        verify(naverApiUtil).news("속보", 1, Sort.SIM);
        verifyNoMoreInteractions(naverApiUtil);
        assertThat(step.getExecutionContext().containsKey(NewsCollectionCheckpoint.NAVER_UNTIL)).isFalse();
    }

    @Test
    void dateWindowOverlapsCheckpointAndRelevanceIgnoresIt() {
        var slot = Slot.at(START.minusDays(1)).orElseThrow();
        var checkpoint = mock(NewsCollectionCheckpoint.class);
        when(checkpoint.lastNaverCutoff()).thenReturn(Optional.of(slot.start().minusMinutes(5)))
                .thenReturn(Optional.of(slot.start().minusHours(8)));
        assertThat(newsReader.scanStart(slot, slot.start(), null)).isEqualTo(slot.start().minusMinutes(15));
        assertThat(newsReader.scanStart(slot, slot.start(), checkpoint)).isEqualTo(slot.start().minusMinutes(7));
        assertThat(newsReader.scanStart(slot, slot.start(), checkpoint)).isEqualTo(slot.start().minusHours(1));
        assertThat(newsReader.scanStart(SLOT, START, checkpoint)).isEqualTo(START.minusHours(1));
        verify(checkpoint, times(2)).lastNaverCutoff();
    }

    @Test
    void skipsPreviouslyClaimedSlotsAndClearsAnyStaleCheckpoint() {
        var step = new StepExecution("insNewsStep", new JobExecution(1L));
        step.getExecutionContext().putString(NewsCollectionCheckpoint.NAVER_UNTIL, START.toString());
        when(budget.claim(any(), any())).thenReturn(Optional.empty());
        assertThat(newsReader.findNaverNewsApi(step, checkpoints).read()).isNull();
        assertThat(step.getExecutionContext().containsKey(NewsCollectionCheckpoint.NAVER_UNTIL)).isFalse();
        verifyNoInteractions(naverApiUtil, newsREP);
    }
}
