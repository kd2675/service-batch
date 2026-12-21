package com.service.batch.service.market;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.service.batch.service.news.search.RecentNewsSearch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.ResourceAccessException;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

import static com.service.batch.service.market.MarketIndex.VIX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class VixReportTest {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private final MarketClient client = mock(MarketClient.class);
    private final ObjectNode quote = JSON.objectNode().put("reutersCode", ".VIX")
            .put("localTradedAt", "2026-12-18T16:15:01-05:00").put("marketStatus", "CLOSE")
            .put("delayTime", 15).put("closePrice", "40.00").put("compareToPreviousClosePrice", "1.00");
    private final ArrayNode rows = JSON.arrayNode();
    private final VixReport report = at("2026-12-21T04:00:00Z");

    private static VixReport at(String time) {
        return new VixReport(Clock.fixed(Instant.parse(time), ZoneOffset.UTC));
    }

    private void setup() {
        when(client.index(".VIX")).thenReturn(quote);
        when(client.indexPrices(VIX, 1)).thenReturn(rows);
        var day = LocalDate.of(2026, 12, 18);
        for (int i = 0; i < 30; i++) {
            rows.addObject().put("worldIndexSymbol", ".VIX").put("localTradedAt", day + "T16:15:00-05:00")
                    .put("closePrice", 40 - i).put("compareToPreviousClosePrice", 1);
            do { day = day.minusDays(1); } while (day.getDayOfWeek().getValue() > 5);
        }
    }

    @Test
    void comparesOnlyPriorClosesAndReusesBothRequestsAcrossPeriods() {
        setup();
        assertThat(report.render(client, "")).contains("미국 변동성지수 VIX 40.00", "+1.00p (+2.56%)",
                "2026-12-18 16:15 뉴욕", "2026-12-19 06:15 KST", "장 마감 · 15분 지연",
                "직전 20거래일 평균 29.50", "평균 대비 +35.59%", "20.00 ~ 39.00 · 최고치 초과", "5거래일 12/14",
                "±11.47%", "1표준편차", "네이버 증권", "Cboe").doesNotContain("갱신 지연", "확인 불가");
        assertThat(report.render(client, "5")).contains("상승 5일", "+14.29%");
        assertThat(report.render(client, "30")).contains("30거래일", "상승 30일", "+300.00%");
        verify(client).index(".VIX");
        verify(client).indexPrices(VIX, 1);
        verifyNoMoreInteractions(client);
    }

    @Test
    void intradayTickCanDifferFromDailySnapshotWithSamePreviousClose() {
        setup();
        quote.put("closePrice", "38").put("compareToPreviousClosePrice", "-1").put("marketStatus", "OPEN");
        assertThat(at("2026-12-18T21:33:00Z").render(client, "5"))
                .contains("-1.00p (-2.56%)", "29.50", "상승 4일 / 하락 1일", "장중").doesNotContain("갱신 지연", "최고치 초과");
    }

    @Test
    void convertsSummerTimeAndFlagsNewLow() {
        setup();
        quote.put("localTradedAt", "2026-07-10T20:15:00Z").put("closePrice", "19").put("compareToPreviousClosePrice", "-20");
        for (var row : rows) {
            var day = LocalDate.parse(row.path("localTradedAt").asText().substring(0, 10)).minusWeeks(23);
            ((ObjectNode) row).put("localTradedAt", day + "T16:15:00-04:00");
        }
        assertThat(at("2026-07-10T20:35:00Z").render(client, "")).contains(
                "2026-07-10 16:15 뉴욕", "2026-07-11 05:15 KST", "최저치 미만");
    }

    @Test
    void staleOrInterruptedHistoryDoesNotInvalidateTheQuote() {
        setup();
        when(client.indexPrices(VIX, 1)).thenThrow(new ResourceAccessException("timeout"));
        assertThat(report.render(client, "")).contains("VIX 40.00", "추세 확인 불가", "±11.47%").doesNotContain("평균 대비");
    }

    @ParameterizedTest
    @CsvSource({"worldIndexSymbol,.IXIC", "localTradedAt,2026-12-17", "compareToPreviousClosePrice,4"})
    void rejectsMismatchedDailySnapshot(String field, String value) {
        setup();
        ((ObjectNode) rows.get(0)).put(field, value);
        assertThat(report.render(client, "30")).contains("VIX 40.00", "30거래일 추세 확인 불가")
                .doesNotContain("평균 대비", "종가 범위");
    }

    @Test
    void duplicateDateStopsOnlyAffectedWindows() {
        setup();
        ((ObjectNode) rows.get(10)).put("localTradedAt", rows.get(9).path("localTradedAt").asText());
        assertThat(report.render(client, "5")).contains("평균 확인 불가", "상승 5일");
        assertThat(report.render(client, "30")).contains("30거래일 추세 확인 불가");
    }

    @ParameterizedTest
    @CsvSource({"reutersCode,.IXIC", "closePrice,0", "closePrice,NaN", "compareToPreviousClosePrice,40",
            "localTradedAt,2026-12-22T16:15:00-05:00", "localTradedAt,2026-12-11T16:15:00-05:00",
            "localTradedAt,2026-12-19T16:15:00-05:00"})
    void rejectsInvalidQuoteWithoutPromotingDailyData(String field, String value) {
        setup();
        quote.put(field, value);
        assertThat(report.render(client, "")).contains("VIX 시세 확인 불가").doesNotContain("평균 대비", "±");
    }

    @Test
    void warnsWhenOpenTickIsOldOrNewWeekdayCloseIsMissing() {
        setup();
        assertThat(at("2026-12-21T15:00:00Z").render(client, "")).contains("갱신 지연");
        quote.put("marketStatus", "OPEN");
        assertThat(at("2026-12-18T22:00:00Z").render(client, "")).contains("갱신 지연");
    }

    @Test
    void unavailableQuoteDoesNotCacheFailure() {
        setup();
        when(client.index(".VIX")).thenThrow(new ResourceAccessException("timeout")).thenReturn(quote);
        assertThat(report.render(client, "")).contains("VIX 시세 확인 불가");
        assertThat(report.render(client, "")).contains("VIX 40.00");
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "5 30", "60", "코스피"})
    void rejectsInvalidPeriodBeforeCallingProvider(String period) {
        assertThat(report.render(client, period)).contains("사용법", "$VIX 5", "$VIX 30");
        verifyNoInteractions(client);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "VIX_LIVE_TEST", matches = "true")
    void readsVixWithoutPosting() {
        var news = mock(RecentNewsSearch.class);
        var indices = new IndexReport(new MarketClient(), news);
        assertThat(indices.render(VIX, "30")).contains("미국 변동성지수 VIX", "뉴욕", "KST", "평균 대비",
                "30거래일", "상승", "S&P 500").doesNotContain("확인 불가");
        verifyNoInteractions(news);
    }
}
