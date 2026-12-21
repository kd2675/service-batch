package com.service.batch.service.market;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

import static com.service.batch.service.market.MarketIndex.KR_SENTIMENT;
import static com.service.batch.service.market.MarketIndex.US_SENTIMENT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class FearGreedReportTest {
    private final MarketClient client = mock(MarketClient.class);
    private final FearGreedReport report = new FearGreedReport(
            Clock.fixed(Instant.parse("2026-12-21T03:00:00Z"), ZoneOffset.UTC));
    private static final String US = """
            Date,Fear Greed,Rating
            2026-12-14,0,extreme fear
            2026-12-15,25,fear
            2026-12-16,50,neutral
            2026-12-17,75,greed
            2026-12-18,100,extreme greed
            """;
    private static final String KR = """
            <section><svg aria-label="0 / 100 — 극도의 공포"></svg>
            <span>기준일: 2026-12-18</span><h1>코스피 공포탐욕지수</h1>
            <div>전 거래일</div><div>50</div></section>
            <h2>코스피 · 심리 변화</h2><p>2026-12-18 · 종가 확정 · 12. 18. 16:30 KST</p>
            <table><thead><tr><th>날짜</th><th>공포점수</th><th>구간</th><th>전일 대비</th></tr></thead>
            <tbody><tr><td>2026-12-18</td><td>0</td><td>극도의 공포</td><td>-50 pt</td></tr>
            <tr><td>2026-12-17</td><td>50</td><td>중립</td><td>—</td></tr></tbody></table>
            """;

    @Test
    void usesPointChangesAndCachesByMarketIndependentOfWindow() {
        when(client.fearGreed(US_SENTIMENT)).thenReturn(US.getBytes(StandardCharsets.UTF_8));
        when(client.fearGreed(KR_SENTIMENT)).thenReturn(KR.getBytes(StandardCharsets.UTF_8));
        assertThat(report.render(client, US_SENTIMENT, "")).contains("100.0/100 · 극단적 탐욕", "2026-12-18 뉴욕",
                "+25.0점", "최근 5회", "평균 50.0", "최저 0.0", "최고 100.0", "CNN").doesNotContain("%", "VIX");
        assertThat(report.render(client, US_SENTIMENT, "30")).contains("30회 추이 확인 불가");
        assertThat(report.render(client, KR_SENTIMENT, "5")).contains("0.0/100 · 극도의 공포", "-50.0점",
                "2026-12-18 16:30 KST", "Appnaly", "종가 확정").doesNotContain("CNN", "VKOSPI");
        verify(client).fearGreed(US_SENTIMENT);
        verify(client).fearGreed(KR_SENTIMENT);
        verifyNoMoreInteractions(client);
    }

    @Test
    void rendersOneFencedChartWithAbsoluteScoresAndDates() {
        when(client.fearGreed(US_SENTIMENT)).thenReturn(US.getBytes(StandardCharsets.UTF_8));
        String text = report.render(client, US_SENTIMENT, "");
        assertThat(text).isEqualTo(report.render(client, US_SENTIMENT, "5"))
                .contains("12/17 75.0점 → 12/18 100.0점", "첫날 대비 +100.0점", "최저 0.0점 (12/14)",
                        "최고 100.0점 (12/18)", "극단적 공포", "상승 확률", "막대 한 칸은 5점")
                .doesNotContain("![", "file_ids");
        assertThat(chart(text)).containsExactly("12/14   0.0 │", "12/15  25.0 │█████",
                "12/16  50.0 │██████████", "12/17  75.0 │███████████████",
                "12/18 100.0 │████████████████████");
    }

    @Test
    void includesAllThirtyObservationsFromOldestToLatestAndKeepsMobileWidth() {
        var csv = new StringBuilder("Date,Fear Greed,Rating\n");
        var first = LocalDate.of(2026, 11, 9);
        first.datesUntil(first.plusDays(40)).filter(day -> day.getDayOfWeek().getValue() <= 5)
                .forEach(day -> csv.append(day).append(day.equals(first) ? ",0,extreme fear\n" :
                        day.equals(first.plusDays(39)) ? ",100,extreme greed\n" : ",55,neutral\n"));
        when(client.fearGreed(US_SENTIMENT)).thenReturn(csv.toString().getBytes(StandardCharsets.UTF_8));
        String text = report.render(client, US_SENTIMENT, "30");
        var rows = chart(text);
        assertThat(rows).hasSize(12).allSatisfy(row -> assertThat(row.length()).isLessThanOrEqualTo(34));
        assertThat(rows.getFirst()).isEqualTo("100│" + " ".repeat(29) + "█");
        assertThat(rows.get(4)).isEqualTo(" 60│ " + "▄".repeat(28) + "█");
        assertThat(rows.get(9)).isEqualTo(" 10│ " + "█".repeat(29));
        assertThat(rows.getLast()).contains("11/09", "11/30", "12/18");
        assertThat(text).contains("최근 30회", "세로 한 칸은 10점", "첫날 대비 +100.0점");
    }

    private static java.util.List<String> chart(String text) {
        assertThat(text).containsOnlyOnce("\n\n```\n").containsOnlyOnce("\n```\n\n");
        return text.split("```\n")[1].lines().toList();
    }

    @Test
    void aSingleObservationHasNoInventedHistoryOrComparison() {
        when(client.fearGreed(US_SENTIMENT)).thenReturn(
                "Date,Fear Greed,Rating\n2026-12-17,40,fear".getBytes(StandardCharsets.UTF_8));
        assertThat(report.render(client, US_SENTIMENT, "30")).contains("40.0/100", "발표 지연", "확보한 자료 1회")
                .doesNotContain("```", "평균", "첫날 대비", "→");
    }

    @Test
    void showsFlatSeriesAndUsesOnlyAvailableDays() {
        when(client.fearGreed(KR_SENTIMENT)).thenReturn(KR.replace(">50<", ">0<").replace(">중립<", ">극도의 공포<").getBytes(StandardCharsets.UTF_8));
        String text = report.render(client, KR_SENTIMENT, "30");
        assertThat(text).contains("확보한 자료 2회", "최근 2회", "변동 없음", "같은 수준", "고점 대비 낙폭", "기간 내내 0.0점")
                .doesNotContain("-0.0점", "+0.0점", "위축");
        assertThat(chart(text)).hasSize(2);
    }

    @Test
    void roundedSubtractionMatchesTheDisplayedNumbers() {
        String header = "Date,Fear Greed,Rating\n";
        when(client.fearGreed(US_SENTIMENT)).thenReturn((header +
                "2026-12-17,25.76,fear\n2026-12-18,40.43,fear").getBytes(StandardCharsets.UTF_8));
        assertThat(report.render(client, US_SENTIMENT, "5")).contains("25.8점 → 12/18 40.4점", "+14.6점", "개선됐지만");
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-12-21,40,fear", "2026-12-18,101,greed", "2026-12-18,NaN,fear",
            "2026-12-18,-1,fear", "2026-12-19,22,fear", "2026-12-11,21,fear", "2026-12-18,50,@all"})
    void rejectsInvalidObservationsAndRetries(String row) {
        when(client.fearGreed(US_SENTIMENT)).thenReturn(("Date,Fear Greed,Rating\n" + row).getBytes(StandardCharsets.UTF_8),
                US.getBytes(StandardCharsets.UTF_8));
        assertThat(report.render(client, US_SENTIMENT, "")).contains("확인 불가").doesNotContain("@all", "/100");
        assertThat(report.render(client, US_SENTIMENT, "")).contains("100.0/100");
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-12-18", "코스피 공포탐욕지수", "종가 확정", "극도의 공포",
            "공포점수", "기준일", "0 / 100", ">50</div>", "2026-12-17"})
    void rejectsMismatchedDomesticSource(String field) {
        when(client.fearGreed(KR_SENTIMENT)).thenReturn(KR.replace(field, "wrong").getBytes(StandardCharsets.UTF_8));
        assertThat(report.render(client, KR_SENTIMENT, "")).contains("확인 불가").doesNotContain("/100");
    }

    @Test
    void invalidWindowNeverCallsProvider() {
        assertThat(report.render(client, US_SENTIMENT, "한국")).contains("$미국공포탐욕지수 30");
        assertThat(report.render(client, KR_SENTIMENT, "20")).contains("$한국공포탐욕지수 5");
        verifyNoInteractions(client);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "FEAR_GREED_LIVE_TEST", matches = "true")
    void readsBothDailySourcesWithoutPosting() {
        var live = new MarketClient();
        var reports = new FearGreedReport(Clock.systemUTC());
        for (var index : new MarketIndex[]{US_SENTIMENT, KR_SENTIMENT}) {
            for (String period : new String[]{"5", "30"}) {
                var result = reports.render(live, index, period);
                System.out.println(result);
                assertThat(result).contains(index.label, "/100", "최근 " + period + "회", "평균")
                        .doesNotContain("확인 불가");
                if (index == KR_SENTIMENT) assertThat(result).contains("Appnaly · 코스피");
                assertThat(result).containsOnlyOnce("\n\n```\n").doesNotContain("![", "file_ids");
            }
        }
    }
}
