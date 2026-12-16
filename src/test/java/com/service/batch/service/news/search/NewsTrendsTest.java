package com.service.batch.service.news.search;

import com.service.batch.database.crawling.dto.NewsHeadline;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class NewsTrendsTest {
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 16, 12, 0);

    private NewsHeadline article(String title, String path, int minutes) {
        return new NewsHeadline(title, "https://news.test/" + path, NOW.minusMinutes(minutes));
    }

    @Test
    void issuesDeduplicateHeadlinesLinksRepeatedWordsAndOverlappingTopics() {
        var rows = List.of(article("[속보] 반도체 수출 반도체 호조", "a", 10),
                article("반도체 수출 반도체 호조!", "b", 15),
                article("반도체 수출 흑자", "a", 20), article("반도체 수출 증가", "c", 45));
        assertThat(NewsTrends.summarize(rows, NOW, false)).contains("반도체** 2건", "https://news.test/a")
                .doesNotContain("2. **", "속보");
    }

    @Test
    void risingUsesNonOverlappingThreeHourWindowsAndPositiveGrowth() {
        var rows = List.of(article("반도체가 오름", "a", 1), article("반도체 수출", "b", 15),
                article("반도체 양산", "c", 180), article("반도체 전망", "d", 181));
        assertThat(NewsTrends.summarize(rows, NOW, true)).contains("반도체** 1 → 3건");
        assertThat(NewsTrends.summarize(rows, NOW, false)).contains("반도체** 4건");
    }

    @Test
    void preservesKoreanNounsAndCleansSearchMarkup() {
        var rows = List.of(article("<b>국제유가</b> 상승", "a", 1), article("국제유가 하락", "b", 2),
                article("경기도 버스", "c", 3), article("경기도 교통", "d", 4));
        assertThat(NewsTrends.summarize(rows, NOW, false))
                .contains("국제유가** 2건", "경기도** 2건").doesNotContain("<b>", "국제유**");
    }

    @Test
    void missingBaselineIsNotZeroGrowth() {
        assertThat(NewsTrends.summarize(List.of(article("금리 상승", "a", 20)), NOW, true))
                .contains("비교 자료가 부족");
    }

    @Test
    void repeatedStoriesAcrossBothWindowsNeverProduceAnArtificialSpike() {
        var rows = List.of(article("반도체 수출 증가", "a", 2), article("반도체 업종 강세", "b", 5),
                article("반도체 신규 투자", "c", 8), article("환율 상승", "other", 100),
                article("반도체 수출 증가", "d", 200),
                article("반도체 업종 강세", "e", 220), article("반도체 신규 투자", "f", 240),
                article("오늘 날씨 흐림", "g", 270));
        assertThat(NewsTrends.summarize(rows, NOW, true)).doesNotContain("0 → 3건").contains("충족하는 키워드가 없습니다");
        assertThat(NewsTrends.summarize(rows.subList(4, 8), NOW, true)).contains("최근 수집 기사가 없어");
    }

    @Test
    void reprintsDoNotBecomeTheRepresentativeOfNewCoverage() {
        var rows = List.of(article("2차전지 과거", "a", 2), article("2차전지 신규", "b", 4),
                article("2차전지 상승", "c", 5), article("2차전지 확대", "d", 6),
                article("환율 상승", "other", 100), article("2차전지 과거", "f", 220));
        assertThat(NewsTrends.summarize(rows, NOW, true)).contains("2차전지** 1 → 3건", "2차전지 신규")
                .doesNotContain("과거");
    }

    @Test
    void includesTechnicalKeywordsAndWarnsAboutDelayedData() {
        var rows = List.of(article("5G 확대 2026", "a", 90), article("5G 상용화 2026", "b", 100),
                article("3D 기술", "c", 110), article("3D 영화", "d", 120));
        assertThat(NewsTrends.summarize(rows, NOW, false)).contains("5G** 2건", "3D** 2건", "수집 지연")
                .doesNotContain("**2026**");
    }

    @Test
    void cachesEachWindowIndependently() {
        var repo = org.mockito.Mockito.mock(com.service.batch.database.crawling.repository.NewsREP.class);
        var trends = new NewsTrends(repo);
        trends.issues();
        trends.issues();
        trends.rising();
        trends.rising();
        org.mockito.Mockito.verify(repo, org.mockito.Mockito.times(2)).headlines(
                org.mockito.Mockito.any(), org.mockito.Mockito.any());
    }

    @Test
    void technicalKeywordsDoNotRequireStandaloneToken() {
        for (String keyword : List.of("AI", "5G", "2차전지")) {
            var rows = List.of(article(keyword + "가 바꾼 세상", "a", 1), article(keyword + "는 성장", "b", 2),
                    article(keyword + "의 미래", "c", 3));
            assertThat(NewsTrends.summarize(rows, NOW, false)).contains(keyword + "** 3건");
        }
    }

    @Test
    void keepsFinancialSignsDecimalsAndScores() {
        var rows = List.of(article("반도체 +10%", "a", 1), article("반도체 -10%", "b", 2),
                article("반도체 1.5%", "c", 3), article("반도체 15%", "d", 4),
                article("반도체 3:0", "e", 5), article("반도체 30", "f", 6));
        assertThat(NewsTrends.summarize(rows, NOW, false)).contains("반도체** 6건");
    }

    @Test
    void noRankingAcrossAnExtendedCollectionGap() {
        var rows = List.of(article("반도체 수요", "a", 1), article("반도체 공급", "b", 2),
                article("반도체 투자", "c", 3), article("환율 급등", "d", 355), article("증시 하락", "e", 357));
        assertThat(NewsTrends.summarize(rows, NOW, true)).contains("공백", "보류").doesNotContain("0 → 3건");
    }

    @Test
    void distinguishesOutletsOnSharedPortal() {
        assertThat(NewsLink.publisher("https://n.news.naver.com/mnews/article/123/456", "naverApi"))
                .isEqualTo("naver:123");
        assertThat(NewsLink.publisher("https://news.naver.com/read?oid=321&aid=7", "naverApi"))
                .isEqualTo("naver:321");
    }
}
