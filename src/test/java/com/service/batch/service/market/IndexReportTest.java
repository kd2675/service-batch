package com.service.batch.service.market;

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

import static com.service.batch.service.market.MarketIndex.KOSPI;
import static com.service.batch.service.market.MarketIndex.NASDAQ;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class IndexReportTest {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final LocalDate DATE = LocalDate.of(2026, 12, 16);
    private final MarketClient market = mock(MarketClient.class);
    private final RecentNewsSearch news = mock(RecentNewsSearch.class);
    private final IndexReport report = new IndexReport(market, news);

    @Test
    @EnabledIfEnvironmentVariable(named = "KOSPI_LIVE_TEST", matches = "true")
    void readsPublicMarketWithoutPosting() {
        String message = new IndexReport(new MarketClient(), news).render(KOSPI, "");
        assertThat(message).contains("**코스피 ", "KST", "거래일 추세", "원/달러").doesNotContain("확인 불가");
    }

    @ParameterizedTest
    @ValueSource(strings = {"90", "1", "5 30", "-5", "뉴스"})
    void rejectsUnsupportedPeriodBeforeFetching(String period) {
        assertThat(report.render(KOSPI, period)).contains("사용법", "$k 5", "$k 30");
        assertThat(report.render(NASDAQ, period)).contains("사용법", "$e 5", "$e 30");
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
        when(market.exchange("USD")).thenReturn(quote);
        when(market.indexPrices(KOSPI, 1)).thenReturn(prices(0));
        when(market.indexPrices(KOSPI, 2)).thenReturn(prices(30));
        var info = JSON.objectNode();
        info.putObject("dealTrendInfo").put("bizdate", "20261216").put("personalValue", "+1,200")
                .put("foreignValue", "-900").put("institutionalValue", "-300");
        info.putObject("upDownStockInfo").put("riseCount", "50").put("fallCount", "40").put("steadyCount", "10");
        when(market.kospiIndicators()).thenReturn(info);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "NASDAQ_LIVE_TEST", matches = "true")
    void readsNasdaqCompositeWithoutPosting() {
        String message = new IndexReport(new MarketClient(), news).render(NASDAQ, "");
        assertThat(message).contains("**나스닥 종합 ", "뉴욕", "KST", "30거래일", "60일", "S&P 500", "다우존스")
                .doesNotContain("확인 불가", "순매수");
    }

    private void setupNasdaq() {
        var quote = JSON.objectNode().put("reutersCode", ".IXIC").put("closePrice", "1,060.00")
                .put("compareToPreviousClosePrice", "1").put("fluctuationsRatio", "0.09")
                .put("marketStatus", "CLOSE").put("localTradedAt", "2026-12-16T16:00:00-05:00");
        when(market.index(".IXIC")).thenReturn(quote);
        when(market.index(".INX")).thenReturn(quote.deepCopy().put("reutersCode", ".INX"));
        when(market.index(".DJI")).thenReturn(quote.deepCopy().put("reutersCode", ".DJI"));
        when(market.exchange("USD")).thenReturn(quote);
        var daily = prices(0);
        daily.withObject("/0").put("localTradedAt", "2026-12-16T21:00:00Z");
        when(market.indexPrices(NASDAQ, 1)).thenReturn(daily);
        when(market.indexPrices(NASDAQ, 2)).thenReturn(prices(30));
    }

    @Test
    void nasdaqUsesNewYorkDatesAndItsOwnNewsAndPeers() {
        setupNasdaq();
        when(news.marketHeadlines(new RecentNewsQuery("나스닥", List.of("나스닥"), 0, 3))).thenReturn(List.of(
                NewsEntity.builder().title("나스닥 상승").link("https://example.org/news").pubDate(DATE.atTime(10, 0)).build()));
        assertThat(report.render(NASDAQ, "")).contains("나스닥 종합 1,060.00", "2026-12-16 16:00 뉴욕",
                "2026-12-17 06:00 KST", "장 마감", "전일 종가 1,059.00", "시가 대비 +0.95%",
                "5일 +0.47% · 20일 +1.92% · 60일 +6.00%", "30거래일", "12/16 (+2.91%)",
                "S&P 500 1,060.00", "다우존스 1,060.00", "[나스닥 상승](https://example.org/news)", "worldstock/index/.IXIC")
                .doesNotContain("코스피", "코스닥", "순매수", "종목 수", "확인 불가");
        verify(market, never()).kospiIndicators();
    }

    @ParameterizedTest
    @ValueSource(strings = {"5", "30"})
    void nasdaqWindowSurvivesUnavailableRelatedData(String period) {
        setupNasdaq();
        when(market.index(".DJI")).thenThrow(new RestClientException("timeout"));
        when(news.marketHeadlines(any())).thenThrow(new RestClientException("offline"));
        var text = report.render(NASDAQ, period);
        assertThat(text).contains(period + "거래일", "상승 " + period + "일", "다우존스 확인 불가", "뉴스**\n확인 불가")
                .doesNotContain("60일");
        assertThat(text.split("`")[1]).hasSize(Integer.parseInt(period));
        verify(market, never()).indexPrices(NASDAQ, 2);
    }

    @Test
    void acceptsOneCentOfRoundingButStopsAtAHistoricalGap() {
        var daily = prices(0);
        daily.withObject("/1").put("compareToPreviousClosePrice", "1.01");
        daily.withObject("/7").put("compareToPreviousClosePrice", "1.02");
        var history = new IndexTrend(NASDAQ, DATE, 1060, daily);
        assertThat(history.change(5)).isEqualTo("+0.47%");
        assertThat(history.change(20)).isEqualTo("확인 불가");
    }

    @Test
    void rejectsDifferentTradingDaysAndHandlesDaylightSavingTime() {
        var row = JSON.objectNode().put("localTradedAt", "2026-07-10T04:30:00Z");
        assertThat(NASDAQ.tradingDay(row)).isEqualTo(LocalDate.of(2026, 7, 10));
        var history = new IndexTrend(NASDAQ, DATE, 1060, prices(1));
        assertThat(history.change(5)).isEqualTo("확인 불가");
    }

    @Test
    void overviewUsesPreviousCloseOfOldestDayAndLinksNews() {
        setupMarket();
        when(news.marketHeadlines(new RecentNewsQuery("코스피", List.of("코스피"), 0, 3))).thenReturn(List.of(
                NewsEntity.builder().title("코스피 상승").link("https://example.org/news").pubDate(DATE.atTime(10, 0)).build()));
        assertThat(report.render(KOSPI, "")).contains("1,060.00", "전일 종가 1,059.00", "시가 대비 +0.95%",
                "개인 +1,200 · 외국인 -900 · 기관 -300", "상승 50 · 하락 40 · 보합 10",
                "5일 +0.47% · 20일 +1.92% · 60일 +6.00%", "30거래일", "코스닥 1,060.00", "원/달러 1,060.00원",
                "[코스피 상승](https://example.org/news)");
    }

    @ParameterizedTest
    @ValueSource(strings = {"5", "30"})
    void periodShowsSelectedWindowOnly(String period) {
        setupMarket();
        String message = report.render(KOSPI, period);
        assertThat(message).contains(period + "거래일", "상승 " + period + "일").doesNotContain("60일");
        assertThat(message.split("`")[1]).hasSize(Integer.parseInt(period));
        verify(market, never()).indexPrices(KOSPI, 2);
    }

    @Test
    void keepsQuoteWhenSecondaryServicesFailOrDatesDiffer() {
        setupMarket();
        when(market.kospiIndicators()).thenReturn(JSON.objectNode().set("dealTrendInfo",
                JSON.objectNode().put("bizdate", "20261215").put("personalValue", "123")));
        when(market.indexPrices(KOSPI, 1)).thenReturn(prices(1));
        when(news.marketHeadlines(any())).thenThrow(new RestClientException("disabled"));
        when(market.exchange("USD")).thenThrow(new RestClientException("timeout"));
        assertThat(report.render(KOSPI, "")).contains("1,060.00", "순매수(억원) 확인 불가", "30거래일 추세 확인 불가",
                "원/달러 확인 불가", "뉴스**\n확인 불가");
    }

    @Test
    void keepsFirstMonthWhenSecondPageIsMissing() {
        setupMarket();
        when(market.indexPrices(KOSPI, 2)).thenReturn(null);
        assertThat(report.render(KOSPI, "")).contains("5일 +0.47%", "60일 확인 불가", "30거래일 11/17");
    }

    @Test
    void doesNotInventMissingQuote() {
        when(market.index("KOSPI")).thenThrow(new RestClientException("timeout"));
        assertThat(report.render(KOSPI, "")).contains("시세를 조회하지 못했습니다");
    }
}
