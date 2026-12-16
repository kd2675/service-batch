package com.service.batch.service.kospi;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.service.batch.database.crawling.entity.NewsEntity;
import com.service.batch.service.news.search.RecentNewsQuery;
import com.service.batch.service.news.search.RecentNewsSearch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.RestClientException;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class KospiReportTest {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final LocalDate DATE = LocalDate.of(2026, 12, 16);
    private final NaverMarket market = mock(NaverMarket.class);
    private final RecentNewsSearch news = mock(RecentNewsSearch.class);
    private final KospiReport report = new KospiReport(market, news);

    @Test
    @EnabledIfEnvironmentVariable(named = "KOSPI_LIVE_TEST", matches = "true")
    void readsPublicMarketWithoutPosting() {
        String message = new KospiReport(new NaverMarket(), news).render("");
        assertThat(message).contains("**코스피 ", "KST", "거래일 추세", "원/달러").doesNotContain("확인 불가");
    }

    @ParameterizedTest
    @ValueSource(strings = {"90", "1", "5 30", "-5", "뉴스"})
    void rejectsUnsupportedPeriodBeforeFetching(String period) {
        assertThat(report.render(period)).contains("사용법", "$k 5", "$k 30");
        verifyNoInteractions(market, news);
    }

    private static ArrayNode prices(int offset) {
        var rows = JSON.arrayNode();
        for (int i = offset; i < offset + 30; i++) {
            rows.addObject().put("localTradedAt", DATE.minusDays(i).toString())
                    .put("closePrice", 1060 - i).put("compareToPreviousClosePrice", 1)
                    .put("openPrice", 1050).put("highPrice", 1061).put("lowPrice", 1045);
        }
        return rows;
    }

    private void setupMarket() {
        var quote = JSON.objectNode().put("closePrice", "1,060.00").put("compareToPreviousClosePrice", "1")
                .put("marketStatus", "OPEN").put("fluctuationsRatio", "0.09")
                .put("localTradedAt", DATE + "T10:30:00+09:00");
        when(market.index("KOSPI")).thenReturn(quote);
        when(market.index("KOSDAQ")).thenReturn(quote);
        when(market.dollar()).thenReturn(quote);
        when(market.prices(1)).thenReturn(prices(0));
        when(market.prices(2)).thenReturn(prices(30));
        var info = JSON.objectNode();
        info.putObject("dealTrendInfo").put("bizdate", "20261216").put("personalValue", "+1,200")
                .put("foreignValue", "-900").put("institutionalValue", "-300");
        info.putObject("upDownStockInfo").put("riseCount", "50").put("fallCount", "40").put("steadyCount", "10");
        when(market.indicators()).thenReturn(info);
    }

    @Test
    void overviewUsesPreviousCloseOfOldestDayAndLinksNews() {
        setupMarket();
        when(news.marketHeadlines(new RecentNewsQuery("코스피", List.of("코스피"), 0, 3))).thenReturn(List.of(
                NewsEntity.builder().title("코스피 상승").link("https://example.org/news").pubDate(DATE.atTime(10, 0)).build()));
        assertThat(report.render("")).contains("1,060.00", "전일 종가 1,059.00", "시가 대비 +0.95%",
                "개인 +1,200 · 외국인 -900 · 기관 -300", "상승 50 · 하락 40 · 보합 10",
                "5일 +0.47% · 20일 +1.92% · 60일 +6.00%", "30거래일", "코스닥 1,060.00", "원/달러 1,060.00원",
                "[코스피 상승](https://example.org/news)");
    }

    @ParameterizedTest
    @ValueSource(strings = {"5", "30"})
    void periodShowsSelectedWindowOnly(String period) {
        setupMarket();
        String message = report.render(period);
        assertThat(message).contains(period + "거래일", "상승 " + period + "일").doesNotContain("60일");
        assertThat(message.split("`")[1]).hasSize(Integer.parseInt(period));
        verify(market, never()).prices(2);
    }

    @Test
    void keepsQuoteWhenSecondaryServicesFailOrDatesDiffer() {
        setupMarket();
        when(market.indicators()).thenReturn(JSON.objectNode().set("dealTrendInfo",
                JSON.objectNode().put("bizdate", "20261215").put("personalValue", "123")));
        when(market.prices(1)).thenReturn(prices(1));
        when(news.marketHeadlines(any())).thenThrow(new RestClientException("disabled"));
        when(market.dollar()).thenThrow(new RestClientException("timeout"));
        assertThat(report.render("")).contains("1,060.00", "순매수(억원) 확인 불가", "30거래일 추세 확인 불가",
                "원/달러 확인 불가", "뉴스**\n확인 불가");
    }

    @Test
    void keepsFirstMonthWhenSecondPageIsMissing() {
        setupMarket();
        when(market.prices(2)).thenReturn(null);
        assertThat(report.render("")).contains("5일 +0.47%", "60일 확인 불가", "30거래일 11/17");
    }

    @Test
    void doesNotInventMissingQuote() {
        when(market.index("KOSPI")).thenThrow(new RestClientException("timeout"));
        assertThat(report.render("")).contains("시세를 조회하지 못했습니다");
    }
}
