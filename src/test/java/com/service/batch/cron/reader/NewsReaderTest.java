package com.service.batch.cron.reader;

import com.service.batch.database.crawling.repository.NewsREP;
import com.service.batch.utils.NaverApiUtil;
import com.service.batch.service.news.api.vo.NaverNewsApiItemVO;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.http.ResponseEntity;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

@ExtendWith(MockitoExtension.class)
class NewsReaderTest {
    @Mock
    private NewsREP newsREP;
    @Mock
    private NaverApiUtil naverApiUtil;

    private NewsReader newsReader;

    @BeforeEach
    void setUp() {
        newsReader = new NewsReader(newsREP, naverApiUtil);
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

    @Test
    void queriesOnlyTheTwelveNaverCollectionKeywords() {
        when(naverApiUtil.conn(eq("news"), anyString(), eq(100), eq(1), eq("date")))
                .thenReturn(ResponseEntity.ok("{\"items\":[]}"));
        LocalDateTime from = LocalDateTime.of(2026, 12, 3, 2, 40);

        newsReader.collectNaverNews(from, from.plusMinutes(15));

        ArgumentCaptor<String> keyword = ArgumentCaptor.forClass(String.class);
        verify(naverApiUtil, times(12)).conn(eq("news"), keyword.capture(), eq(100), eq(1), eq("date"));
        assertThat(keyword.getAllValues())
                .containsExactly("속보", "ai", "주식", "코인", "할인", "세일", "이", "가", "다", "을", "고", "하");
    }

    @Test
    void coversTheMissedWindowNormalizesTimeZoneAndDeduplicatesAcrossKeywords() {
        String payload = """
                {"items":[
                  {"link":"https://previous-slot","pubDate":"Wed, 02 Dec 2026 17:40:00 +0000"},
                  {"link":"https://known","pubDate":"Thu, 03 Dec 2026 02:42:00 +0900"},
                  {"link":"https://next-slot","pubDate":"Thu, 03 Dec 2026 02:45:00 +0900"},
                  {"link":"https://invalid","pubDate":"unknown"}
                ]}
                """;
        when(naverApiUtil.conn(eq("news"), anyString(), eq(100), eq(1), eq("date"))).thenReturn(ResponseEntity.ok(payload));
        when(newsREP.findExistingLinks(argThat(links -> links.contains("https://known"))))
                .thenReturn(List.of("https://known"));

        var result = newsReader.collectNaverNews(LocalDateTime.of(2026, 12, 3, 2, 40), LocalDateTime.of(2026, 12, 3, 2, 45));

        assertThat(result.complete()).isTrue();
        assertThat(result.items()).extracting(NaverNewsApiItemVO::getLink).containsExactly("https://previous-slot");
    }

    @Test
    void aBrokenUpstreamResponseDoesNotLookLikeAnEmptySuccessfulScan() {
        when(naverApiUtil.conn(eq("news"), anyString(), eq(100), eq(1), eq("date"))).thenReturn(ResponseEntity.ok("{"));
        assertThatThrownBy(() -> newsReader.collectNaverNews(
                LocalDateTime.of(2026, 12, 3, 2, 40), LocalDateTime.of(2026, 12, 3, 2, 45)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void archivesOnlyArticlesOlderThanThreeDaysInSeoul() {
        ZoneId seoul = ZoneId.of("Asia/Seoul");
        LocalDateTime lowerBound = LocalDateTime.now(seoul).minusDays(3);
        var reader = newsReader.newsFindAllFixPage0(mock(EntityManagerFactory.class));
        LocalDateTime upperBound = LocalDateTime.now(seoul).minusDays(3);
        Map<?, ?> parameters = (Map<?, ?>) ReflectionTestUtils.getField(reader, "parameterValues");

        assertThat((LocalDateTime) parameters.get("date")).isBetween(lowerBound, upperBound);
        assertThat(ReflectionTestUtils.getField(reader, "queryString").toString())
                .contains("e.pubDate < :date", "order by e.pubDate, e.id");
    }
}
