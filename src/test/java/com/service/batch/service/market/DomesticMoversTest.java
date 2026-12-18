package com.service.batch.service.market;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static com.service.batch.service.market.MarketRanking.Market.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class DomesticMoversTest {
    private final MarketClient client = mock(MarketClient.class);
    private final MarketReport report = new MarketReport(client);
    private final ArrayNode kospi = JsonNodeFactory.instance.arrayNode();
    private final ArrayNode kosdaq = JsonNodeFactory.instance.arrayNode();

    private ObjectNode add(ArrayNode rows, String code, String name, double ratio, long won) {
        return rows.addObject().put("itemCode", code).put("stockName", name).put("stockEndType", "stock")
                .put("closePrice", "10,000").put("fluctuationsRatio", ratio).put("accumulatedTradingValueRaw", won)
                .put("localTradedAt", "2026-12-17T15:30:00+09:00");
    }

    private void stub(boolean up) {
        when(client.ranking(KOSPI, up, 1)).thenReturn(kospi);
        when(client.ranking(KOSDAQ, up, 1)).thenReturn(kosdaq);
    }

    @Test
    void highTurnoverOutsideFirstFiveMakesDomesticListAndBothModesShareQuotes() {
        add(kospi, "000001", "코스피상승", 10, 10_000_000_000L);
        for (int i = 0; i < 5; i++) add(kosdaq, "A" + i, "소액" + i, 29.9, 9_999_999_999L);
        add(kosdaq, "053800", "안랩", 25.71, 380_500_000_000L).put("closePrice", "308,000");
        add(kosdaq, "B", "엔키화이트햇", 23.34, 982_500_000_000L);
        add(kosdaq, "C", "강도부족", 9.99, 999_000_000_000L);
        stub(true);

        String result = report.movers();
        assertThat(result).containsSubsequence("1. 엔키화이트햇", "2. 안랩 (코스닥 053800) +25.71% · 308,000원 · 3,805.00억원",
                        "3. 코스피상승", "100.00억원", "국내 하락 확인 불가")
                .doesNotContain("소액", "강도부족", "나스닥");
        assertThat(report.movers("거래대금")).isEqualTo(result);
        assertThat(report.movers("kosdaq")).contains("1. 소액", "6. 안랩").doesNotContain("코스피상승");
        verify(client).ranking(KOSDAQ, true, 1);
        verify(client, never()).ranking(eq(NASDAQ), anyBoolean(), anyInt());
    }

    @Test
    void excludesFundsAndSpacsAndHandlesMillionWonDisplayAndMissingValues() {
        add(kospi, "A", "펀드", -17, 300_000_000_000L).put("stockEndType", "etf");
        add(kospi, "B", "채권", -15, 300_000_000_000L).put("stockEndType", "etn");
        add(kosdaq, "C", "한국제7호스팩", -20, 200_000_000_000L);
        add(kosdaq, "D", "하락경계", -10, 0).put("accumulatedTradingValue", "10,000").remove("accumulatedTradingValueRaw");
        add(kosdaq, "E", "오류값", -11, 0).put("accumulatedTradingValueRaw", "1,00,00");
        add(kosdaq, "F", "소폭하락", -9.99, 50_000_000_000L);
        stub(false);
        assertThat(report.movers()).contains("거래대금 미확인 1종목", "1. 하락경계", "-10.00%", "100.00억원")
                .doesNotContain("펀드", "채권", "한국제7호스팩", "오류값", "소폭하락");
        assertThat(report.movers("코스닥")).contains("소폭하락").doesNotContain("한국제7호스팩");
    }

    @Test
    void distinguishesDifferentDatesAndEmptyResultsFromNetworkFailure() {
        add(kospi, "A", "전일", 20, 20_000_000_000L).put("localTradedAt", "2026-12-16T15:30:00+09:00");
        add(kosdaq, "B", "당일", 18, 18_000_000_000L);
        stub(true);
        var down = JsonNodeFactory.instance.arrayNode();
        add(down, "C", "미달", -9, 40_000_000_000L);
        when(client.ranking(KOSPI, false, 1)).thenReturn(down);
        when(client.ranking(KOSDAQ, false, 1)).thenReturn(down);
        assertThat(report.movers()).contains("거래일 불일치", "조건 충족 종목 없음").doesNotContain("1. ", "확인 불가");
    }

    @Test
    void passesOneHundredCandidatesAndCutsAfterSortingAcrossMarkets() {
        for (int i = 1; i <= 100; i++) add(kosdaq, "A" + i, "일반" + i, 20, 10_000_000_000L + i);
        var second = JsonNodeFactory.instance.arrayNode();
        add(second, "X", "다음페이지", 11, 300_000_000_000L);
        add(kospi, "Y", "다른시장", 15, 200_000_000_000L);
        stub(true);
        assertThat(report.movers("기타")).contains("사용법");
        when(client.ranking(KOSDAQ, true, 2)).thenReturn(second);
        assertThat(report.movers()).contains("1. 다음페이지", "2. 다른시장", "10. 일반93")
                .doesNotContain("11. 일반", "일반92");
        verify(client, never()).ranking(KOSDAQ, true, 3);
    }

    @Test
    void boundsCallsAndMarksPartialCoverageOnAnExtremeDay() {
        for (int i = 0; i < 100; i++) add(kosdaq, "A" + i, "급등" + i, 20, 11_000_000_000L);
        add(kospi, "B", "일반", 15, 20_000_000_000L);
        when(client.ranking(eq(KOSDAQ), eq(true), anyInt())).thenReturn(kosdaq);
        when(client.ranking(KOSPI, true, 1)).thenReturn(kospi);
        String result = report.movers();
        assertThat(result).contains("일부 집계", "최대 500개").containsOnlyOnce("급등0 (");
        verify(client, times(5)).ranking(eq(KOSDAQ), eq(true), anyInt());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MARKET_LIVE_TEST", matches = "true")
    void readsDomesticMoversWithoutCredentials() {
        String result = new MarketReport(new MarketClient()).movers();
        assertThat(result).contains("**국내 상승**", "**국내 하락**").doesNotContain("확인 불가", "거래일 불일치");
    }
}
