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
    void inflectedNounsUseTheSameBaseAcrossWindowsWithoutAStandaloneExample() {
        var rows = List.of(article("배터리에서는 공급 확대", "a", 2),
                article("배터리에도 신규 투자", "b", 35),
                article("배터리까지 수출 증가", "c", 110),
                article("배터리로부터 전력 확보", "d", 200));
        assertThat(NewsTrends.summarize(rows, NOW, false)).contains("**배터리** 4건");
        assertThat(NewsTrends.summarize(rows, NOW, true)).contains("**배터리** 1 → 3건");
    }

    @Test
    void prefersTheWholeCompoundOnTiesButCountsSharedPartsOncePerTitle() {
        var rows = List.of(article("금리인하가 시작됐다", "a", 2), article("금리인하로 상승했다", "b", 10));
        assertThat(NewsTrends.summarize(rows, NOW, false)).contains("**금리인하** 2건")
                .doesNotContain("**금리**", "**인하**");
        var mixed = List.of(rows.getFirst(), article("기준금리 동결, 금리 전망", "c", 20));
        assertThat(NewsTrends.summarize(mixed, NOW, false)).contains("**금리** 2건");
    }

    @Test
    void stopwordOnlyHeadlinesDoNotProduceARanking() {
        var rows = List.of(article("기자가 뉴스를 발표했다", "a", 1), article("기자가 뉴스를 공개했다", "b", 2));
        assertThat(NewsTrends.summarize(rows, NOW, false)).contains("집계 기준을 충족하는 키워드가 없습니다");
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
        assertThat(NewsTrends.summarize(rows, NOW, true)).doesNotContain("0 → 3건", "수집 지연")
                .contains("중복 제외 후 최근 1시간 신규 기사가 없어", "보류");
        var withRecent = new java.util.ArrayList<>(rows);
        withRecent.set(3, article("환율 상승", "other", 50));
        assertThat(NewsTrends.summarize(withRecent, NOW, true)).doesNotContain("0 → 3건")
                .contains("충족하는 키워드가 없습니다");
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

    @Test
    void spellingChangesAloneDoNotCreateGrowth() {
        for (String[] variants : List.of(new String[]{"금리 인하", "금리인하"}, new String[]{"SK 하이닉스", "SK하이닉스"},
                new String[]{"한은", "한국은행"}, new String[]{"국제 유가", "국제유가"})) {
            var rows = List.of(article(variants[1] + " 논의", "a", 2), article(variants[1] + " 전망", "b", 45),
                    article(variants[1] + " 기대", "c", 120), article(variants[0] + " 발표", "d", 200),
                    article(variants[0] + " 효과", "e", 220), article(variants[0] + " 분석", "f", 240));
            assertThat(NewsTrends.summarize(rows, NOW, true)).as(variants[0])
                    .contains("집계 기준을 충족하는 키워드가 없습니다").doesNotContain("0 → 3건");
            assertThat(NewsTrends.summarize(rows, NOW, false)).contains("**" + variants[1] + "** 6건");
        }
    }

    @Test
    void keepsOppositeTrendsVisibleAndUsesOriginalTitleInTheLink() {
        var rows = List.of(article("금리 인하 논의", "a", 1), article("금리인상 우려", "b", 10),
                article("금리인하 기대", "c", 30), article("금리 인상 예고", "d", 50),
                article("금리인하 전망", "e", 80), article("금리인상 검토", "f", 130),
                article("수출 확대", "g", 200), article("환율 상승", "h", 230), article("주가 하락", "i", 250));
        assertThat(NewsTrends.summarize(rows, NOW, false)).contains("**금리인하** 3건", "**금리인상** 3건",
                "[금리 인하 논의](https://news.test/a)").doesNotContain("**금리**");
        assertThat(NewsTrends.summarize(rows, NOW, true)).contains("**금리인하** 0 → 3건", "**금리인상** 0 → 3건");
    }

    @Test
    void doesNotTurnDistinctProductsOrAmountsIntoOneTrend() {
        var rows = List.of(article("GPT-4.1 3.5GHz 출시", "a", 1), article("GPT-4.2 4.5GHz 도입", "b", 45),
                article("GPT-4.5 5.5GHz 성능", "c", 120), article("여행 정보", "d", 200));
        assertThat(NewsTrends.summarize(rows, NOW, true)).doesNotContain("0 → 3건");
    }

    @Test
    void isolatedPriceAndIncidentStoriesDoNotShareABaseline() {
        var rows = List.of(article("삼성전자 52주 신고가", "a", 1), article("현대차 장중 신고가", "b", 45),
                article("LG전자 신고가 경신", "c", 110), article("화재 신고가 접수됐다", "d", 200));
        assertThat(NewsTrends.summarize(rows, NOW, true)).contains("**신고가** 0 → 3건").doesNotContain("**신고**");
    }

    @Test
    void aliasesCannotTurnReprintsIntoNewCoverage() {
        var rows = List.of(article("한국은행 금리인하 논의", "a", 1), article("한은 수출 분석", "b", 25),
                article("한은 환율 우려", "c", 100), article("한은 금리 인하 논의", "d", 180),
                article("한국은행 환율 우려", "e", 200), article("한국은행 수출 분석", "f", 240));
        assertThat(NewsTrends.summarize(rows, NOW, false)).contains("**한국은행** 3건");
        assertThat(NewsTrends.summarize(rows, NOW, true)).doesNotContain("→ 3건");
    }

    @Test
    void compoundsDoNotHideIndependentCoverageOfTheBroaderKeyword() {
        var rows = List.of(article("금리인하 논의", "a", 1), article("금리인하 기대", "b", 2),
                article("금리 변동 전망", "c", 3), article("대출 금리 상승", "d", 4));
        assertThat(NewsTrends.summarize(rows, NOW, false)).contains("**금리** 4건", "**금리인하** 2건");
    }

    @Test
    void linksAndTitlesFormOneStoryEvenWhenTheConnectingRowComesLast() {
        var rows = List.of(article("배터리 수출", "a", 1), article("배터리 공급", "b", 2),
                article("배터리 수출", "b", 3), article("배터리 공급", "c", 4));
        assertThat(NewsTrends.summarize(rows, NOW, false)).contains("집계 기준을 충족하는 키워드가 없습니다");
    }

    @Test
    void reprintChainsStayInTheirOriginalWindowRegardlessOfRowOrder() {
        var rows = List.of(article("배터리 공급", "b", 1), article("배터리 수출", "b", 15),
                article("배터리 양산", "c", 45), article("배터리 투자", "d", 110),
                article("배터리 수출", "a", 196), article("배터리 산업", "e", 230));
        assertThat(NewsTrends.summarize(rows, NOW, true)).doesNotContain("**배터리**");
    }

    @Test
    void stripsOnlyTrackingFieldsAndKeepsTheLatestOriginalLink() {
        var rows = List.of(article("배터리 공급", "story?id=42&utm_source=rss", 1),
                article("배터리 수출", "story?utm_medium=email&id=42", 2),
                article("배터리 양산", "story?id=43", 3));
        assertThat(NewsTrends.summarize(rows, NOW, false)).contains("**배터리** 2건",
                "https://news.test/story?id=42&utm_source=rss").doesNotContain("**배터리** 3건");
    }

    @Test
    void duplicatedHeadlinesCannotFillAGapInTheComparison() {
        var rows = List.of(article("반도체 1위", "a", 1), article("반도체 2위", "b", 2),
                article("반도체 3위", "c", 3), article("반도체 1위", "d", 100),
                article("반도체 1위", "e", 150), article("수출 동향", "f", 260));
        assertThat(NewsTrends.summarize(rows, NOW, true)).contains("공백", "보류").doesNotContain("0 → 3건");
    }

    @Test
    void headlineIdentityRetainsCountriesAndSubjectsButIgnoresEditorialLabels() {
        var countries = List.of(article("美 반도체 수출 제한", "a", 1), article("中 반도체 수출 제한", "b", 2),
                article("日 반도체 수출 제한", "c", 3));
        assertThat(NewsTrends.summarize(countries, NOW, false)).contains("**반도체** 3건");
        var subjects = List.of(article("[삼성전자] 반도체 공급 논의", "a", 1), article("[LG전자] 반도체 공급 논의", "b", 2));
        assertThat(NewsTrends.summarize(subjects, NOW, false)).contains("**반도체** 2건", "삼성전자");
        var variants = List.of(article("특징주 삼성전자 상승", "a", 1), article("삼성전자 상승", "b", 2),
                article("[속보] &lt;b&gt;삼성전자&lt;/b&gt; 상승", "c", 3));
        assertThat(NewsTrends.summarize(variants, NOW, false)).doesNotContain("**삼성전자**");
    }

    @Test
    void commonContextCannotHideSeparateDecisionsInTheSameRanking() {
        for (String subject : List.of("한국은행", "기준금리")) {
            String prefix = subject.equals("한국은행") ? "한국은행 금리 " : "기준금리 ";
            var rows = List.of(article(prefix + "인상 검토", "a", 1), article(prefix + "인하 전망", "b", 10),
                    article(prefix + "인하 논의", "c", 20), article(prefix + "인상 예고", "d", 30));
            assertThat(NewsTrends.summarize(rows, NOW, false))
                    .contains("**금리인하** 2건", "**금리인상** 2건");
        }
    }

    @Test
    void lateEmptyOrMalformedRowsCannotBreakTheWholeReport() {
        var rows = List.of(article("  ", "a", 1), article(null, "b", 2),
                article("반도체 양산", "c", 10), article("반도체 공급", "d", 20));
        assertThat(NewsTrends.summarize(rows, NOW, false)).contains("**반도체** 2건");
    }

    @Test
    void staleCoverageAndRecentReprintsHaveDifferentMessages() {
        var old = List.of(article("반도체 수요", "a", 61), article("배터리 공급", "b", 210));
        assertThat(NewsTrends.summarize(old, NOW, true)).contains("최근 1시간 기사 없음", "보류");
        var copies = List.of(article("배터리 공급", "c", 10), old.getLast());
        assertThat(NewsTrends.summarize(copies, NOW, true)).contains("최근 3시간", "중복", "보류")
                .doesNotContain("수집 지연");
    }

    @Test
    void editorialLabelsStrippedByTheFeedAndParenthesizedUpdatesAreNotNewStories() {
        var rows = List.of(article("속보 반도체 수출 증가", "a", 1),
                article("반도체 수출 증가(종합2보)", "b", 2), article("[속보] 반도체 수출 증가", "c", 3),
                article("반도체 수출 증가", "d", 4), article("반도체 공급", "e", 8));
        assertThat(NewsTrends.summarize(rows, NOW, false)).contains("**반도체** 2건");
    }

    @Test
    void headlinesWithoutKeywordsDoNotInflateTheSample() {
        var rows = List.of(article("배터리 수요", "a", 1), article("배터리 공급", "b", 30),
                article("배터리 가격", "c", 100), article("금리 변동", "d", 200),
                article("오늘 뉴스", "e", 210), article("기자가 발표했다", "f", 220));
        assertThat(NewsTrends.summarize(rows, NOW, true))
                .contains("표본 부족 가능 · 직전 1건 / 최근 3건", "**배터리** 0 → 3건");
    }

    @Test
    void simultaneousReportsUseIndependentTokenStreams() throws Exception {
        var rows = List.of(article("한은 금리 논의", "a", 1), article("한국은행 회의", "b", 45),
                article("한은이 발표했다", "c", 100), article("한국은행 전망", "d", 210));
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(4)) {
            var reports = java.util.stream.IntStream.range(0, 16)
                    .mapToObj(i -> pool.submit(() -> NewsTrends.summarize(rows, NOW, i % 2 == 0))).toList();
            for (int i = 0; i < reports.size(); i++) {
                assertThat(reports.get(i).get()).contains(i % 2 == 0 ? "**한국은행** 1 → 3건" : "**한국은행** 4건");
            }
        }
    }

    @Test
    void discoversUnlistedNamesAndCompoundsWithoutPerNameRules() {
        for (var parts : List.of(List.of("네오", "블루", "테크"), List.of("루미", "노바", "랩스"),
                List.of("전력", "반도체"), List.of("우주", "탐사선"), List.of("XYZ", "랩스"),
                List.of("빅", "테크"), List.of("K", "모빌리티"), List.of("에코", "링크"))) {
            var full = String.join("", parts);
            var spaced = String.join(" ", parts);
            var rows = List.of(article(spaced + " 수요", "a", 1), article(full + "에서는 투자", "b", 15),
                    article(full + " 생산", "c", 100), article(spaced + " 공급", "d", 205));
            assertThat(NewsTrends.summarize(rows, NOW, false)).as(full).contains("**" + full + "** 4건")
                    .doesNotContain("**" + parts.getFirst() + "**");
            assertThat(NewsTrends.summarize(rows, NOW, true)).as(full).contains("**" + full + "** 1 → 3건");
        }
    }

    @Test
    void infersTheSameVocabularyEvenWhenOnlyOlderHeadlinesUseCompactSpelling() {
        var rows = List.of(article("오로라 엔진 설계", "a", 1), article("오로라 엔진 개발", "b", 10),
                article("오로라 엔진 공급", "c", 100), article("오로라엔진 발표", "d", 205));
        assertThat(NewsTrends.summarize(rows, NOW, true)).contains("**오로라엔진** 1 → 3건");
        assertThat(NewsTrends.summarize(rows.subList(0, 3), NOW, false)).doesNotContain("**오로라엔진**");
    }

    @Test
    void neverJoinsAcrossParticlesPunctuationOrProtectedCodes() {
        var rows = List.of(article("전력반도체 공급", "a", 1), article("전력과 반도체 수요", "b", 2),
                article("전력·반도체 투자", "c", 3), article("전력 HBM4 반도체 수출", "d", 4),
                article("전력을 반도체에 공급", "e", 5));
        assertThat(NewsTrends.summarize(rows, NOW, false)).doesNotContain("**전력반도체**")
                .contains("**반도체** 5건");
    }

    @Test
    void doesNotPromotePartialTermsFromOtherReportsOrDuplicateArticles() {
        var rows = List.of(article("테라로직스 과제", "a", 2), article("테라 로직스 과제", "b", 3),
                article("테라로직스 투자", "c", 30));
        assertThat(NewsTrends.summarize(rows, NOW, false)).contains("**테라로직스** 2건");
        assertThat(NewsTrends.summarize(rows.subList(0, 2), NOW, false)).doesNotContain("**테라로직스**");
    }

    @Test
    void changingHowNoriSplitsANameCannotCreateAnIncreaseOfItsParts() {
        var rows = List.of(article("에코 링크 수요", "a", 1), article("에코 링크 납품", "b", 15),
                article("에코 링크 협상", "c", 105), article("에코링크 개발", "d", 205),
                article("에코링크 제품", "e", 230), article("에코링크 투자", "f", 250));
        assertThat(NewsTrends.summarize(rows, NOW, true)).contains("충족하는 키워드가 없습니다");
        assertThat(NewsTrends.summarize(rows, NOW, false)).contains("**에코링크** 6건");
    }
}
