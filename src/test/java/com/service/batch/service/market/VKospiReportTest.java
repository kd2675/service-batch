package com.service.batch.service.market;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.service.batch.service.news.search.RecentNewsSearch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.web.client.ResourceAccessException;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

import static com.service.batch.service.market.MarketIndex.VKOSPI;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class VKospiReportTest {
    private final MarketClient client = mock(MarketClient.class);
    private final VKospiReport report = new VKospiReport(Clock.fixed(Instant.parse("2026-12-21T04:00:00Z"), ZoneOffset.UTC));
    private final ArrayNode sessions = JsonNodeFactory.instance.arrayNode();
    private final ArrayNode labels = JsonNodeFactory.instance.arrayNode();
    private final ArrayNode prices = JsonNodeFactory.instance.arrayNode();

    VKospiReportTest() {
        LocalDate date = LocalDate.of(2026, 12, 21);
        for (int i = 0; i < 40; i++) {
            sessions.addObject().put("localTradedAt", date.toString());
            if (i >= 2) {
                labels.insert(0, date.toString());
                prices.insert(0, 42 - i);
            }
            do { date = date.minusDays(1); } while (date.getDayOfWeek().getValue() > 5);
        }
    }

    private String page() {
        return """
                <section id="vk" data-name="VKOSPI" data-asof="2026-12-17"></section>
                <script type="application/json" id="mcData">
                {"vk":{"freq":"d","labels":%s,"datasets":[{"label":"VKOSPI","data":%s}]}}
                </script>
                """.formatted(labels, prices);
    }

    private void setup(String html) {
        when(client.vkospiPage()).thenReturn(html.getBytes(StandardCharsets.UTF_8));
        when(client.kospiTradingDays()).thenReturn(sessions);
    }

    @Test
    void verifiesConsecutiveSessionsAndCachesDataAcrossPeriods() {
        setup(page());
        assertThat(report.render(client, "")).contains("코스피 공포지수 VKOSPI 40.00", "+1.00p (+2.56%)",
                "2026-12-17 종가", "2026-12-21", "2거래일 전", "직전 20거래일 평균 29.50", "코스피 200", "±11.47%")
                .doesNotContain("장중", "뉴욕", "S&P 500", "확인 불가");
        assertThat(report.render(client, "5")).contains("상승 5일", "+14.29%");
        assertThat(report.render(client, "30")).contains("상승 30일", "+300.00%");
        verify(client).vkospiPage();
        verify(client).kospiTradingDays();
        verifyNoMoreInteractions(client);
    }

    @Test
    void missingSessionStopsOnlyLongerWindows() {
        labels.remove(labels.size() - 10);
        prices.remove(prices.size() - 10);
        setup(page());
        assertThat(report.render(client, "5")).contains("상승 5일", "평균 확인 불가");
        assertThat(report.render(client, "30")).contains("30거래일 추세 확인 불가");
    }

    @Test
    void cannotUseEarlierSessionAsPreviousClose() {
        labels.remove(labels.size() - 2);
        prices.remove(prices.size() - 2);
        setup(page());
        assertThat(report.render(client, "")).contains("VKOSPI 40.00", "전일 대비 확인 불가", "추세 확인 불가")
                .doesNotContain("평균 대비", "2.56%");
    }

    @Test
    void calendarFailurePreservesDatedObservationOnly() {
        setup(page());
        when(client.kospiTradingDays()).thenThrow(new ResourceAccessException("timeout"));
        assertThat(report.render(client, "")).contains("2026-12-17 종가", "거래일 대조 불가", "전일 대비 확인 불가")
                .doesNotContain("평균 대비");
    }

    @Test
    void rejectsObservationOnNonTradingDay() {
        sessions.remove(2);
        setup(page());
        assertThat(report.render(client, "")).contains("거래일과 일치하지 않습니다").doesNotContain("40.00", "±");
    }

    @Test
    void exactlyTwentyPriorClosesAreEnoughForComparison() {
        prices.set(prices.size() - 22, JsonNodeFactory.instance.nullNode());
        setup(page());
        assertThat(report.render(client, "30")).contains("직전 20거래일 평균 29.50", "30거래일 추세 확인 불가");
    }

    @ParameterizedTest
    @CsvSource({"VKOSPI,VIX", "2026-12-17,2026-12-21", "2026-12-17,2026-12-09",
            "2026-12-17,2026-12-19", "2026-12-17,2026-12-22", "mcData,other", "40],0]", "40],null]"})
    void rejectsWrongInstrumentBadPriceAndUnpublishedOrStaleClose(String before, String after) {
        setup(page().replace(before, after));
        assertThat(report.render(client, "")).contains("VKOSPI 종가 확인 불가").doesNotContain("±", "S&P 500");
    }

    @Test
    void rejectsInvalidPeriodBeforeIo() {
        assertThat(report.render(client, "60")).contains("사용법", "$공포지수 코스피 30");
        verifyNoInteractions(client);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "VKOSPI_LIVE_TEST", matches = "true")
    void readsPublishedDailySeriesAndChecksAgainstRealSessionsWithoutPosting() {
        var news = mock(RecentNewsSearch.class);
        var indices = new IndexReport(new MarketClient(), news);
        assertThat(indices.render(VKOSPI, "30")).contains("코스피 공포지수 VKOSPI", "종가", "직전 20거래일 평균",
                "30거래일", "코스피 200", "Macro Dashboard").doesNotContain("확인 불가", "대조 불가", "S&P 500");
        verifyNoInteractions(news);
    }
}
