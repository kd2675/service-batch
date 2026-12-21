package com.service.batch.service.market;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import org.springframework.web.client.RestClient;

@Component
class MarketClient {
    private static final String NAVER = "https://api.stock.naver.com/";
    private static final String DOMESTIC = "https://m.stock.naver.com/api/";
    private final RestClient client;
    private final Semaphore permits = new Semaphore(24);

    MarketClient() {
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(900)).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(1800);
        client = RestClient.builder().requestFactory(factory).build();
    }

    JsonNode exchange(String symbol) {
        return get(NAVER + "marketindex/exchange/FX_{symbol}KRW", symbol).path("exchangeInfo");
    }

    JsonNode search(String query) {
        return get("https://ac.stock.naver.com/ac?q={query}&target=stock", query).path("items");
    }

    JsonNode quote(String code, boolean domestic) {
        return get((domestic ? DOMESTIC : NAVER) + "stock/{code}/basic", code);
    }

    JsonNode history(String code, boolean domestic) {
        return get((domestic ? DOMESTIC : NAVER) + "stock/{code}/price?pageSize=6&page=1", code);
    }

    private JsonNode get(String url, Object... args) {
        return fetch(JsonNode.class, url, args);
    }

    private <T> T fetch(Class<T> type, String url, Object... args) {
        if (!permits.tryAcquire()) throw new MarketCache.MissingQuote();
        try {
            T body = client.get().uri(url, args).retrieve().body(type);
            if (body == null) throw new MarketCache.MissingQuote();
            return body;
        } finally {
            permits.release();
        }
    }

    private static String indexUrl(String symbol) {
        return (symbol.startsWith(".") ? NAVER : DOMESTIC) + "index/" + symbol;
    }

    JsonNode index(String symbol) {
        return get(indexUrl(symbol) + "/basic");
    }

    JsonNode kospiIndicators() {
        return get(indexUrl(MarketIndex.KOSPI.symbol) + "/integration");
    }

    JsonNode indexPrices(MarketIndex index, int page) {
        return get(indexUrl(index.symbol) + "/price?pageSize=30&page={page}", page);
    }

    JsonNode sessions(boolean domestic) {
        var index = domestic ? MarketIndex.KOSPI : MarketIndex.NASDAQ;
        return get(indexUrl(index.symbol) + "/price?pageSize=10&page=1");
    }

    byte[] fearGreed(MarketIndex index) {
        return switch (index) {
            case US_SENTIMENT -> fetch(byte[].class, "https://raw.githubusercontent.com/whit3rabbit/fear-greed-data/main/fear-greed.csv");
            case KR_SENTIMENT -> fetch(byte[].class, index.source);
            default -> throw new IllegalArgumentException("Not a sentiment index");
        };
    }

    byte[] koreaFearGreedDaily() {
        return fetch(byte[].class, "https://www.koreafeargreed.com/rss.xml");
    }

    byte[] vkospiPage() {
        return fetch(byte[].class, MarketIndex.VKOSPI.source);
    }

    JsonNode kospiTradingDays() {
        // 31 closes for a 30-session change, plus room for publication lag.
        return get(indexUrl(MarketIndex.KOSPI.symbol) + "/price?pageSize=40&page=1");
    }

    JsonNode metals() {
        return get(NAVER + "marketindex/metals");
    }

    JsonNode ranking(MarketRanking.Market market, boolean gainers, int page) {
        String url = market == MarketRanking.Market.NASDAQ
                ? NAVER + "stock/exchange/NASDAQ/{direction}"
                : DOMESTIC + "stocks/{direction}/" + market.name();
        return get(url + "?page={page}&pageSize={size}", gainers ? "up" : "down", page, market.pageSize).path("stocks");
    }
}
