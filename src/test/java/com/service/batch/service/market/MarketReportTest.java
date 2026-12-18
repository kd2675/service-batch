package com.service.batch.service.market;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static com.service.batch.service.market.MarketRanking.Market.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class MarketReportTest {
    private final MarketClient client = mock(MarketClient.class);
    private final MarketReport report = new MarketReport(client);

    @Test
    void yenIsAlreadyPerHundredAndOtherFailuresStayLocal() {
        when(client.exchange("JPY")).thenReturn(JsonNodeFactory.instance.objectNode()
                .put("exchangeCode", "JPY").put("localTradedAt", "2026-12-16T01:00:00Z")
                .put("closePrice", "832.99").put("fluctuationsRatio", "0.50"));
        assertThat(report.exchange()).contains("100엔 **832.99원** (+0.50%) · 2026-12-16 10:00", "1달러 확인 불가");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MARKET_LIVE_TEST", matches = "true")
    void readsExchangeRates() {
        assertThat(new MarketReport(new MarketClient()).exchange()).contains("100엔", "1위안", "1유로", "1달러")
                .doesNotContain("확인 불가");
    }

    @Test
    void convertsOneDonWithoutConvertingFutures() {
        var rows = JsonNodeFactory.instance.arrayNode();
        rows.addObject().put("reutersCode", "M04020000").put("unit", "원/g").put("closePrice", "160,730")
                .put("fluctuationsRatio", "0.4").put("localTradedAt", "2026-12-16T13:00:00+09:00");
        when(client.metals()).thenReturn(rows);
        assertThat(report.gold()).contains("한 돈(3.75g) 약 602,738원", "국제 은 확인 불가");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MARKET_LIVE_TEST", matches = "true")
    void readsGoldAndSilver() {
        assertThat(new MarketReport(new MarketClient()).gold()).contains("한 돈", "트로이온스", "국제 은")
                .doesNotContain("확인 불가");
    }

    @Test
    void ranksTenPerDirectionAndKeepsOtherSectionsOnFailure() {
        var rows = JsonNodeFactory.instance.arrayNode();
        rows.addObject().put("fluctuationsRatio", "N/A");
        for (int i = 0; i < 13; i++) {
            rows.addObject().put("stockEndType", "stock").put("itemCode", "A" + i).put("stockName", "종목" + i).put("closePrice", "100")
                    .put("fluctuationsRatio", 11 - i).put("localTradedAt", "2026-12-16T10:00:00+09:00");
        }
        when(client.ranking(KOSPI, true, 1)).thenReturn(rows);
        when(client.ranking(NASDAQ, false, 1)).thenThrow(new IllegalStateException());
        assertThat(report.movers("전체")).contains("10. 종목9", "나스닥 하락 확인 불가", "코스닥 상승 확인 불가").doesNotContain("종목10", "종목11");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MARKET_LIVE_TEST", matches = "true")
    void readsThreeMarketsInBothDirections() {
        String result = new MarketReport(new MarketClient()).movers("전체");
        assertThat(result).contains("코스피 상승", "코스피 하락", "코스닥 상승", "코스닥 하락", "나스닥 상승", "나스닥 하락", "달러", "원")
                .doesNotContain("확인 불가");
        assertThat(result.lines().filter(line -> line.startsWith("10. ")).count()).isGreaterThanOrEqualTo(4);
    }

    @Test
    void sortsLatestTradingDayAndDeduplicatesBeforeCutoff() {
        var rows = JsonNodeFactory.instance.arrayNode();
        int i = 0;
        for (var code : new String[]{"OLD", "A", "B", "C", "D", "E", "F", "F"}) {
            rows.addObject().put("stockEndType", "stock").put("itemCode", code).put("stockName", "종목" + code).put("closePrice", "100")
                    .put("fluctuationsRatio", -(++i)).put("localTradedAt", code.equals("OLD")
                            ? "2026-12-15T15:30:00+09:00" : "2026-12-16T10:00:00+09:00");
        }
        when(client.ranking(KOSPI, false, 1)).thenReturn(rows);
        assertThat(report.movers("코스피")).contains("1. 종목F", "2. 종목E", "6. 종목A").containsOnlyOnce("종목F").doesNotContain("종목OLD");
    }

    @Test
    void excludesRightsWarrantsUnitsAndEtfsButRetainsPreferredAndAdr() {
        var rows = JsonNodeFactory.instance.arrayNode();
        for (String type : new String[]{"RTS", "UNT", "WRT", "ORD", "ADR", "DEPOSITSHS", "ETFE"}) {
            String symbol = type + ".O";
            rows.addObject().put("symbolCode", type).put("reutersCode", symbol).put("stockName", "종목" + type)
                    .put("closePrice", "3.90").put("fluctuationsRatio", "12.1")
                    .put("localTradedAt", "2026-12-15T16:00:00-05:00");
            when(client.quote(symbol, false)).thenReturn(JsonNodeFactory.instance.objectNode()
                    .put("reutersCode", symbol).put("stockCodeClassificationType", type));
        }
        when(client.ranking(NASDAQ, true, 1)).thenReturn(rows);
        assertThat(report.movers("나스닥")).contains("종목ORD", "종목ADR", "종목DEPOSITSHS", "3종목")
                .doesNotContain("종목RTS", "종목UNT", "종목WRT", "종목ETFE");
    }

    @Test
    void convertsYenOnceAndRejectsBadAmounts() {
        when(client.exchange("JPY")).thenReturn(JsonNodeFactory.instance.objectNode()
                .put("exchangeCode", "JPY").put("localTradedAt", "2026-12-16T01:00:00Z")
                .put("closePrice", "832.99").put("fluctuationsRatio", "0.50"));
        assertThat(report.convert("10,000엔")).contains("83,299원", "100 JPY당");
        assertThat(report.convert("0엔")).contains("사용법");
        assertThat(report.convert("10,00엔")).contains("사용법");
        assertThat(report.convert("100")).contains("사용법");
        verify(client).exchange("JPY");
    }

    @Test
    void marksCachedValuesAndNeverReusesOtherKeys() {
        var cache = new MarketCache<String>(2, java.time.Duration.ZERO);
        cache.get("A", () -> "정상 뉴스 제목에 확인 불가 포함", value -> true);
        var old = cache.get("A", () -> { throw new MarketCache.MissingQuote(); }, value -> true);
        assertThat(old.notice()).contains("이전 조회값");
        assertThat(old.value()).contains("정상 뉴스");
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                cache.get("A", () -> { throw new IllegalArgumentException(); }, value -> true))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                cache.get("B", () -> { throw new MarketCache.MissingQuote(); }, value -> true))
                .isInstanceOf(MarketCache.MissingQuote.class);
    }

    @Test
    void timeLimitInterruptsTheBackgroundWorker() throws Exception {
        var stopped = new java.util.concurrent.CountDownLatch(1);
        var slow = MarketText.part("지연", () -> {
            try {
                Thread.sleep(10000);
                return "완료";
            } catch (InterruptedException e) {
                stopped.countDown();
                return "중단";
            }
        });
        assertThat(slow.get(5, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo("지연 확인 불가");
        assertThat(stopped.await(1, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void filtersByMarketBeforeMakingAnyRequest() {
        assertThat(report.movers("기타")).contains("사용법");
        verifyNoInteractions(client);
        assertThat(report.movers("나스닥")).contains("나스닥 상승", "나스닥 하락").doesNotContain("코스피");
        verify(client, never()).ranking(eq(KOSPI), anyBoolean(), anyInt());
    }

    @Test
    void sharedRatesSupportUnitFirstReverseAndSmallAmounts() {
        when(client.exchange("JPY")).thenReturn(JsonNodeFactory.instance.objectNode()
                .put("exchangeCode", "JPY").put("localTradedAt", java.time.OffsetDateTime.now().toString())
                .put("closePrice", "800").put("fluctuationsRatio", "0.50"));
        assertThat(report.exchange()).contains("100엔 **800원**");
        assertThat(report.convert("JPY 100")).contains("800원");
        assertThat(report.convert("1만엔")).contains("80,000원");
        assertThat(report.convert("10만원 엔")).contains("12,500.00 JPY");
        assertThat(report.convert("10만원")).contains("12,500.00 JPY", "USD 환율 확인 불가");
        assertThat(report.convert("0.0001엔")).contains("0.01원 미만");
        verify(client).exchange("JPY");
    }

    @Test
    void failureDoesNotPromoteLowerRanksOrFanOutToEveryCandidate() {
        var up = JsonNodeFactory.instance.arrayNode();
        var down = JsonNodeFactory.instance.arrayNode();
        for (int i = 1; i <= 50; i++) {
            for (var rows : java.util.List.of(up, down)) {
                String code = (rows == up ? "UP" : "DOWN") + i;
                rows.addObject().put("symbolCode", code).put("reutersCode", code + ".O").put("stockName", code)
                        .put("closePrice", 100).put("fluctuationsRatio", (51 - i) * (rows == up ? 1 : -1))
                        .put("localTradedAt", "2026-12-15T16:00:00-05:00");
            }
        }
        when(client.ranking(NASDAQ, true, 1)).thenReturn(up);
        when(client.ranking(NASDAQ, false, 1)).thenReturn(down);
        when(client.quote(anyString(), eq(false))).thenAnswer(invocation -> {
            String symbol = invocation.getArgument(0);
            if (symbol.startsWith("DOWN") || symbol.equals("UP1.O")) throw new IllegalStateException();
            return JsonNodeFactory.instance.objectNode().put("reutersCode", symbol).put("stockCodeClassificationType", "ORD");
        });
        assertThat(report.movers("나스닥")).contains("나스닥 상승 순위 보류", "나스닥 하락 순위 보류")
                .doesNotContain("1. UP2");
        report.movers("NASDAQ");
        verify(client, times(10)).quote(anyString(), eq(false));
    }

    @Test
    void cancelsOutstandingClassificationWhenInterrupted() throws Exception {
        var rows = JsonNodeFactory.instance.arrayNode();
        var started = new java.util.concurrent.CountDownLatch(5);
        var stopped = new java.util.concurrent.CountDownLatch(5);
        for (int i = 0; i < 5; i++) {
            rows.addObject().put("symbolCode", "C" + i).put("reutersCode", "C" + i + ".O").put("stockName", "회사" + i)
                    .put("closePrice", 1).put("fluctuationsRatio", 5 - i).put("localTradedAt", "2026-12-15T16:00:00-05:00");
        }
        when(client.ranking(NASDAQ, true, 1)).thenReturn(rows);
        when(client.quote(anyString(), eq(false))).thenAnswer(invocation -> {
            started.countDown();
            try {
                Thread.sleep(10000);
            } catch (InterruptedException interrupted) {
                stopped.countDown();
            }
            return null;
        });
        var task = Thread.startVirtualThread(() -> new MarketRanking().render(client, NASDAQ, true, "상승"));
        assertThat(started.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        task.interrupt();
        assertThat(stopped.await(1, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(task.join(java.time.Duration.ofSeconds(1))).isTrue();
    }

    @Test
    void rejectsBrokenThousandsGroupsInsteadOfChangingThePrice() {
        when(client.exchange("USD")).thenReturn(JsonNodeFactory.instance.objectNode()
                .put("exchangeCode", "USD").put("localTradedAt", java.time.OffsetDateTime.now().toString())
                .put("closePrice", "1,42.30").put("fluctuationsRatio", "0"));
        assertThat(report.convert("100달러")).contains("확인 불가").doesNotContain("14,230원");
    }

    @Test
    void futureQuoteDoesNotDisplaceTheEntireTradingDay() {
        var rows = JsonNodeFactory.instance.arrayNode();
        var now = java.time.OffsetDateTime.now();
        for (int days : new int[]{0, 1}) {
            rows.addObject().put("stockEndType", "stock").put("itemCode", "A" + days).put("stockName", "종목" + days)
                    .put("closePrice", "100").put("fluctuationsRatio", 2 + days)
                    .put("localTradedAt", now.plusDays(days).toString());
        }
        when(client.ranking(KOSPI, true, 1)).thenReturn(rows);
        assertThat(report.movers("코스피")).contains("종목0").doesNotContain("종목1");
    }

    @Test
    void recoversAfterTransientMetalsFailureWithoutCachingTheErrorMessage() {
        var rows = JsonNodeFactory.instance.arrayNode();
        rows.addObject().put("reutersCode", "M04020000").put("unit", "원/g").put("closePrice", "160,730")
                .put("fluctuationsRatio", "0.4").put("localTradedAt", java.time.OffsetDateTime.now().toString());
        when(client.metals()).thenThrow(new MarketCache.MissingQuote()).thenReturn(rows);
        assertThat(report.gold()).contains("국내 금 1g 확인 불가");
        assertThat(report.gold()).contains("602,738원");
        assertThat(report.gold()).contains("602,738원");
        verify(client, times(2)).metals();
    }
}
