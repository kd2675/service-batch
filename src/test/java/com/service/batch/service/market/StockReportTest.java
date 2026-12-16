package com.service.batch.service.market;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.service.batch.service.news.search.RecentNewsSearch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class StockReportTest {
    private final MarketClient client = mock(MarketClient.class);
    private final RecentNewsSearch news = mock(RecentNewsSearch.class);

    @Test
    void ambiguousNameShowsCandidatesWithoutFetchingQuotes() throws Exception {
        when(client.search("삼성")).thenReturn(new ObjectMapper().readTree("""
                [{"name":"삼성전자","code":"005930","category":"stock","nationCode":"KOR","reutersCode":"005930"},
                 {"name":"삼성전기","code":"009150","category":"stock","nationCode":"KOR","reutersCode":"009150"}]
                """));
        assertThat(new StockReport(client, news).render("삼성")).contains("$주식 005930", "$주식 009150");
        verify(client, never()).quote(anyString(), anyBoolean());
    }

    @ParameterizedTest
    @ValueSource(strings = {"삼성전자", "삼성전자 5", "005930", "nvda"})
    @EnabledIfEnvironmentVariable(named = "MARKET_LIVE_TEST", matches = "true")
    void readsStockAndHistory(String query) {
        assertThat(new StockReport(new MarketClient(), news).render(query))
                .contains("거래량", "5거래일 전 대비", query.equals("nvda") ? "달러" : "원").doesNotContain("확인 불가");
    }

    @Test
    void stockNewsLinksDoNotMentionTheChannelAndHistoryIsOptional() throws Exception {
        var mapper = new ObjectMapper();
        when(client.search("005930")).thenReturn(mapper.readTree("""
                [{"name":"삼성전자","code":"005930","category":"stock","nationCode":"KOR","reutersCode":"005930"}]
                """));
        when(client.quote("005930", true)).thenReturn(mapper.readTree("""
                {"reutersCode":"005930","closePrice":"100,000","fluctuationsRatio":"1.00",
                 "marketStatus":"CLOSE","localTradedAt":"2026-12-16T15:30:00+09:00"}
                """));
        when(client.history("005930", true)).thenThrow(new IllegalStateException());
        when(news.marketHeadlines(any())).thenReturn(java.util.List.of(com.service.batch.database.crawling.entity.NewsEntity.builder()
                .title("삼성전자 @channel").link("https://news.test/news(1)").pubDate(java.time.LocalDateTime.now()).build()));
        assertThat(new StockReport(client, news).render("005930"))
                .contains("100,000원", "장 마감", "최근 추세 확인 불가", "https://news.test/news%281%29")
                .doesNotContain("@channel");
    }

    @Test
    void staleQuoteKeepsUsVolumeAndDoesNotClaimTheMarketIsOpen() throws Exception {
        var mapper = new ObjectMapper();
        when(client.search("BRKB")).thenReturn(mapper.readTree("""
                [{"name":"버크셔","code":"BRK B","category":"stock","nationCode":"USA","reutersCode":"BRKb"}]
                """));
        when(client.quote("BRKb", false)).thenReturn(mapper.readTree("""
                {"reutersCode":"BRKb","currencyType":{"code":"USD"},"closePrice":"500","fluctuationsRatio":"0",
                 "marketStatus":"OPEN","localTradedAt":"2020-12-16T10:00:00-05:00","accumulatedTradingVolumeRaw":"12345"}
                """));
        when(client.history("BRKb", false)).thenThrow(new IllegalStateException());
        var report = new StockReport(client, news);
        assertThat(report.render("BRK.B")).contains("거래량 12,345주", "갱신 지연").doesNotContain("장중");
        assertThat(report.render("BRK-B")).contains("버크셔");
        verify(client).quote("BRKb", false);
    }

    @Test
    void showsRecentOvernightTradeSeparatelyAndHoldsSplitComparison() throws Exception {
        var mapper = new ObjectMapper();
        var current = java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC);
        var regular = current.minusHours(2);
        when(client.search("ABC")).thenReturn(mapper.readTree("""
                [{"name":"테스트","code":"ABC","category":"stock","nationCode":"USA","reutersCode":"ABC.O"}]
                """));
        var quote = mapper.createObjectNode().put("reutersCode", "ABC.O").put("marketStatus", "CLOSE")
                .put("localTradedAt", regular.toString()).put("closePrice", "100").put("fluctuationsRatio", "2");
        quote.putObject("currencyType").put("code", "USD");
        quote.putObject("overMarketPriceInfo").put("tradingSessionType", "OVERNIGHT")
                .put("overMarketStatus", "OPEN").put("localTradedAt", current.toString())
                .put("overPrice", "110").put("fluctuationsRatio", "10");
        var history = mapper.createArrayNode();
        for (int i = 0; i < 6; i++) {
            history.addObject().put("localTradedAt", regular.minusDays(i).toString())
                    .put("closePrice", i == 0 ? 100 : 500).put("compareToPreviousClosePrice", "2");
        }
        when(client.quote("ABC.O", false)).thenReturn(quote);
        when(client.history("ABC.O", false)).thenReturn(history);
        assertThat(new StockReport(client, news).render("ABC")).contains("장 마감", "야간 거래 110.00달러",
                "5거래일 비교 보류").doesNotContain("-80.00%");
    }

    @ParameterizedTest
    @ValueSource(ints = {600, -1810})
    void invalidExtendedTimeIsHidden(int seconds) throws Exception {
        var mapper = new ObjectMapper();
        var now = java.time.OffsetDateTime.now();
        when(client.search("ABC")).thenReturn(mapper.readTree("""
                [{"name":"예시","code":"ABC","category":"stock","nationCode":"USA","reutersCode":"ABC.O"}]
                """));
        var quote = mapper.createObjectNode().put("reutersCode", "ABC.O").put("marketStatus", "CLOSE")
                .put("localTradedAt", now.minusHours(2).toString()).put("closePrice", "100").put("fluctuationsRatio", "2");
        quote.putObject("currencyType").put("code", "USD");
        quote.putObject("overMarketPriceInfo").put("tradingSessionType", "PRE_MARKET")
                .put("overMarketStatus", "OPEN").put("localTradedAt", now.plusSeconds(seconds).toString())
                .put("overPrice", "110").put("fluctuationsRatio", "10");
        when(client.quote("ABC.O", false)).thenReturn(quote);
        assertThat(new StockReport(client, news).render("ABC")).contains("장 마감").doesNotContain("프리마켓");
    }

    @Test
    void missingSessionCannotTurnOneMonthIntoFiveSessions() throws Exception {
        var mapper = new ObjectMapper();
        var index = mapper.createArrayNode();
        var stocks = mapper.createArrayNode();
        var date = java.time.LocalDate.of(2026, 12, 16);
        for (int days : new int[]{0, 1, 2, 5, 6, 7}) {
            index.addObject().put("localTradedAt", date.minusDays(days).toString());
            stocks.addObject().put("localTradedAt", date.minusDays(days == 7 ? 30 : days).toString())
                    .put("closePrice", days == 7 ? 80 : 100);
        }
        when(client.sessions(false)).thenReturn(index);
        when(client.history("ABC.O", false)).thenReturn(stocks);
        when(client.search("ABC")).thenReturn(mapper.readTree("""
                [{"name":"예시","code":"ABC","category":"stock","nationCode":"USA","reutersCode":"ABC.O"}]
                """));
        when(client.quote("ABC.O", false)).thenReturn(mapper.readTree("""
                {"reutersCode":"ABC.O","currencyType":{"code":"USD"},"closePrice":100,"fluctuationsRatio":0,
                 "marketStatus":"CLOSE","localTradedAt":"2026-12-16T16:00:00-05:00","accumulatedTradingVolumeRaw":"100"}
                """));
        assertThat(new StockReport(client, news).render("ABC")).contains("거래일 불일치").doesNotContain("+25.00%");
        stocks.get(5).withObject("").put("localTradedAt", date.minusDays(7).toString());
        assertThat(new StockReport(client, news).render("ABC")).contains("2026-12-09 종가 기준", "+25.00%");
    }
}
