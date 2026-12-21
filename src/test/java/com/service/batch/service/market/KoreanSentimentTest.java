package com.service.batch.service.market;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static com.service.batch.service.market.MarketIndex.KR_SENTIMENT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class KoreanSentimentTest {
    private static final String PAGE = """
            <section><svg aria-label="38.3 / 100 — 공포"></svg>
            <span>기준일<!-- -->: <!-- -->2026-12-21</span><h1>코스피 공포탐욕지수</h1>
            <div>전 거래일</div><div>33.3</div></section>
            <h2>코스피 · 심리 변화</h2><p>2026-12-21 · 장중 추정 · 12. 21. 15:17 KST</p>
            <table><thead><tr><th>날짜</th><th>공포점수</th><th>구간</th><th>전일 대비</th></tr></thead>
            <tbody><tr><td>2026-12-18<small>검증 전</small></td><td>33.3</td><td>공포</td><td>+8 pt</td></tr>
            <tr><td>2026-12-17</td><td>25.3</td><td>공포</td><td>—</td></tr></tbody></table>
            """;
    private static final String RSS = """
            <rss><channel><item><title>2026년 12월 18일 코스피 공포탐욕지수 31.1 (공포)</title>
            <link>https://www.koreafeargreed.com/history/2026-12-18</link></item>
            <item><title>2026년 12월 17일 코스피 공포탐욕지수 27.6 (공포)</title>
            <link>https://www.koreafeargreed.com/history/2026-12-17</link></item></channel></rss>
            """;
    private static final Instant NOW = Instant.parse("2026-12-21T06:20:00Z");
    private final Clock clock = mock(Clock.class);
    private final MarketClient client = mock(MarketClient.class);

    private FearGreedReport report() {
        when(clock.withZone(KR_SENTIMENT.zone)).thenReturn(clock);
        when(clock.getZone()).thenReturn(KR_SENTIMENT.zone);
        when(clock.instant()).thenReturn(NOW);
        when(client.fearGreed(KR_SENTIMENT)).thenReturn(bytes(PAGE));
        when(client.koreaFearGreedDaily()).thenReturn(bytes(RSS));
        return new FearGreedReport(clock);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void singleRequestForConcurrentCommandsAndAllWindows() throws Exception {
        var report = report();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = IntStream.range(0, 16).mapToObj(i -> workers.submit(() ->
                    report.render(client, KR_SENTIMENT, i % 2 == 0 ? "5" : "30"))).toList();
            for (var result : results) {
                assertThat(result.get()).contains("2026-12-21 15:17 KST", "장중 추정", "마감 후 변경 가능",
                        "12/18 33.3점 → 12/21 38.3점", "+5.0점", "검증 중", "최근 3회", "Appnaly · 코스피")
                        .doesNotContain("종가 확정", "31.1점", "한국 공포탐욕지수](");
            }
        }
        verify(client).fearGreed(KR_SENTIMENT);
        verifyNoMoreInteractions(client);
    }

    @ParameterizedTest
    @ValueSource(strings = {"15:21", "14:19", "25:17"})
    void neverSplicesStaleOrFutureQuotesIntoBackup(String time) {
        var report = report();
        when(client.fearGreed(KR_SENTIMENT)).thenReturn(bytes(PAGE.replace("15:17", time)));
        assertThat(report.render(client, KR_SENTIMENT, "5"))
                .contains("[한국 공포탐욕지수](https://www.koreafeargreed.com/)", "종가", "다른 산식",
                        "12/17 27.6점 → 12/18 31.1점", "+3.5점")
                .doesNotContain("장중 추정", "33.3점", "38.3점", "검증 중");
    }

    @Test
    void bothSlowFeedsStillReturnTheBackupOnTheFirstCommand() {
        var report = report();
        when(client.fearGreed(KR_SENTIMENT)).thenAnswer(call -> {
            Thread.sleep(1620);
            throw new MarketCache.MissingQuote();
        });
        when(client.koreaFearGreedDaily()).thenAnswer(call -> {
            Thread.sleep(1620);
            return bytes(RSS);
        });
        assertThat(report.render(client, KR_SENTIMENT, "5")).contains("31.1/100", "대체 자료");
        assertThat(report.render(client, KR_SENTIMENT, "30")).contains("31.1/100");
        verify(client).fearGreed(KR_SENTIMENT);
        verify(client).koreaFearGreedDaily();
    }

    @Test
    void slowValidPrimaryStillWinsAfterBackupStarts() {
        var report = report();
        var backupStarted = new CountDownLatch(1);
        when(client.fearGreed(KR_SENTIMENT)).thenAnswer(call -> {
            assertThat(backupStarted.await(1800, TimeUnit.MILLISECONDS)).isTrue();
            return bytes(PAGE);
        });
        when(client.koreaFearGreedDaily()).thenAnswer(call -> {
            backupStarted.countDown();
            return bytes(RSS);
        });
        assertThat(report.render(client, KR_SENTIMENT, "")).contains("38.3/100").doesNotContain("대체 자료");
        verify(client).koreaFearGreedDaily();
    }

    @ParameterizedTest
    @CsvSource({"종가 확정,12. 21. 22:00", "종가 잠정,12. 21. 15:21", "종가 검증 전,12. 21. 25:00",
            "종가 확정,12. 22. 15:17", "종가 확정,11. 21. 15:17"})
    void validatesPublicationTimeForEveryCloseStatus(String mode, String stamp) {
        var report = report();
        when(client.fearGreed(KR_SENTIMENT)).thenReturn(bytes(PAGE.replace("장중 추정", mode)
                .replace("12. 21. 15:17", stamp)));
        assertThat(report.render(client, KR_SENTIMENT, "")).contains("대체 자료", "31.1/100").doesNotContain("38.3/100");
    }

    @Test
    void delayNoticeDoesNotHideTheTimestampOrBypassExpiration() {
        var report = report();
        when(client.fearGreed(KR_SENTIMENT)).thenReturn(bytes(PAGE.replace("KST</p>",
                "KST<strong> · <!-- -->갱신 지연 · 마지막 수신값</strong></p>")));
        assertThat(report.render(client, KR_SENTIMENT, "5")).contains("15:17 KST · 장중 추정", "갱신 지연 · 마지막 수신값");
        when(clock.instant()).thenReturn(NOW.plusSeconds(3600));
        assertThat(report.render(client, KR_SENTIMENT, "5")).contains("대체 자료").doesNotContain("38.3/100");
    }

    @ParameterizedTest
    @CsvSource({"24.9,극단적 공포", "25.0,공포", "44.9,공포", "45.0,중립", "55.0,중립", "55.1,탐욕",
            "75.0,탐욕", "75.1,극단적 탐욕"})
    void acceptsDailyProviderBoundaries(String score, String rating) {
        var report = report();
        when(client.fearGreed(KR_SENTIMENT)).thenThrow(new MarketCache.MissingQuote());
        when(client.koreaFearGreedDaily()).thenReturn(bytes(RSS.replace("31.1 (공포)", score + " (" + rating + ")")));
        assertThat(report.render(client, KR_SENTIMENT, "5")).contains(score + "/100 · " + rating, "대체 자료");
    }

    @ParameterizedTest
    @ValueSource(strings = {"99.0 (공포)", "25.0 (극단적 공포)", "45.0 (공포)", "55.0 (탐욕)", "75.0 (극단적 탐욕)"})
    void rejectsIncorrectRatingsInLatestAndHistoricalRssRows(String invalid) {
        var report = report();
        when(client.fearGreed(KR_SENTIMENT)).thenThrow(new MarketCache.MissingQuote());
        when(client.koreaFearGreedDaily()).thenReturn(bytes(RSS.replace("31.1 (공포)", invalid)),
                bytes(RSS.replace("27.6 (공포)", invalid)));
        assertThat(report.render(client, KR_SENTIMENT, "")).contains("확인 불가").doesNotContain("/100");
        when(clock.instant()).thenReturn(NOW.plusSeconds(901));
        assertThat(report.render(client, KR_SENTIMENT, "30")).contains("확인 불가").doesNotContain("/100");
    }

    @Test
    void verifiesRssPublicationTimeInKoreaWhenPresent() {
        var report = report();
        when(client.fearGreed(KR_SENTIMENT)).thenThrow(new MarketCache.MissingQuote());
        String today = RSS.replace("18일", "21일").replace("12-18", "12-21")
                .replaceFirst("</link>", "</link><pubDate>Mon, 21 Dec 2026 06:45:00 GMT</pubDate>");
        when(client.koreaFearGreedDaily()).thenReturn(bytes(today));
        assertThat(report.render(client, KR_SENTIMENT, "")).contains("확인 불가");
        when(clock.instant()).thenReturn(NOW.plusSeconds(1500));
        assertThat(report.render(client, KR_SENTIMENT, "")).contains("31.1/100", "대체 자료");
    }

    @Test
    void prefersThePublishedCloseToAnIntradayEstimateAfterTheSession() {
        var report = report();
        when(clock.instant()).thenReturn(NOW.plusSeconds(1800));
        when(client.koreaFearGreedDaily()).thenReturn(bytes(RSS.replace("18일", "21일").replace("12-18", "12-21")));
        assertThat(report.render(client, KR_SENTIMENT, "5")).contains("2026-12-21 한국", "31.1/100", "다른 산식")
                .doesNotContain("38.3", "장중 추정");
    }

    @Test
    void onRateLimitRespectsRetryAfterEvenWhenTheBackupIsBroken() {
        var report = report();
        var headers = new HttpHeaders();
        headers.set("Retry-After", "1800");
        var limit = HttpClientErrorException.create(HttpStatus.TOO_MANY_REQUESTS, "limit", headers, null, null);
        when(client.fearGreed(KR_SENTIMENT)).thenThrow(limit).thenReturn(bytes(PAGE));
        when(client.koreaFearGreedDaily()).thenReturn(bytes(RSS.replace("31.1", "101")));
        assertThat(report.render(client, KR_SENTIMENT, "5")).contains("확인 불가");
        when(clock.instant()).thenReturn(NOW.plusSeconds(899));
        assertThat(report.render(client, KR_SENTIMENT, "30")).doesNotContain("/100");
        verify(client).koreaFearGreedDaily();
        when(clock.instant()).thenReturn(NOW.plusSeconds(1799));
        assertThat(report.render(client, KR_SENTIMENT, "")).contains("확인 불가");
        verify(client).fearGreed(KR_SENTIMENT);
        when(clock.instant()).thenReturn(NOW.plusSeconds(1800));
        assertThat(report.render(client, KR_SENTIMENT, "")).contains("38.3/100");
        verify(client, times(2)).fearGreed(KR_SENTIMENT);
    }

    @Test
    void rateLimitWithoutHeaderBlocksTheProviderForOneHour() {
        var report = report();
        var limit = HttpClientErrorException.create(HttpStatus.TOO_MANY_REQUESTS, "limit", new HttpHeaders(), null, null);
        when(client.fearGreed(KR_SENTIMENT)).thenThrow(limit).thenReturn(bytes(PAGE.replace("15:17", "16:15")));
        assertThat(report.render(client, KR_SENTIMENT, "")).contains("대체 자료");
        when(clock.instant()).thenReturn(NOW.plusSeconds(3599));
        assertThat(report.render(client, KR_SENTIMENT, "30")).contains("2026-12-21 기준 자료가 없습니다");
        verify(client).fearGreed(KR_SENTIMENT);
        when(clock.instant()).thenReturn(NOW.plusSeconds(3600));
        report.render(client, KR_SENTIMENT, "5");
        verify(client, times(2)).fearGreed(KR_SENTIMENT);
    }

    @Test
    void avoidsDuplicateDatesAndIncorrectMarketLabels() {
        var report = report();
        when(client.fearGreed(KR_SENTIMENT)).thenReturn(bytes(PAGE.replace("2026-12-18", "2026-12-21")),
                bytes(PAGE.replace("38.3 / 100 — 공포", "38.3 / 100 — 탐욕")));
        assertThat(report.render(client, KR_SENTIMENT, "5")).contains("대체 자료");
        when(clock.instant()).thenReturn(NOW.plusSeconds(900));
        assertThat(report.render(client, KR_SENTIMENT, "5")).contains("대체 자료");
    }

    @Test
    void dateAndMalformedRetryHeaders() {
        assertThat(KoreanSentiment.retryAfter("Mon, 21 Dec 2026 07:20:00 GMT", NOW)).isEqualTo(NOW.plusSeconds(3600));
        assertThat(KoreanSentiment.retryAfter("9999999999999999999999", NOW)).isNull();
        assertThat(KoreanSentiment.retryAfter("bad", NOW)).isNull();
    }

    @Test
    void rejectsMismatchedBackupDatesAndCachesFailure() {
        var report = report();
        when(client.fearGreed(KR_SENTIMENT)).thenReturn(bytes(PAGE.replace("33.3</div>", "31.1</div>")));
        when(client.koreaFearGreedDaily()).thenReturn(bytes(RSS.replace("12-18", "12-17")));
        for (String period : new String[]{"", "5", "30"}) {
            assertThat(report.render(client, KR_SENTIMENT, period)).contains("확인 불가").doesNotContain("/100");
        }
        verify(client).fearGreed(KR_SENTIMENT);
        verify(client).koreaFearGreedDaily();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "FEAR_GREED_LIVE_TEST", matches = "true")
    void readsOnlyTheDailyFeedWithoutPosting() {
        var daily = new MarketClient();
        var report = new FearGreedReport(Clock.system(ZoneOffset.UTC));
        when(client.fearGreed(KR_SENTIMENT)).thenThrow(new MarketCache.MissingQuote());
        when(client.koreaFearGreedDaily()).thenReturn(daily.koreaFearGreedDaily());
        String output = report.render(client, KR_SENTIMENT, "30");
        assertThat(output).contains("최근 30회", "[한국 공포탐욕지수]", "다른 산식").doesNotContain("확인 불가");
    }
}
