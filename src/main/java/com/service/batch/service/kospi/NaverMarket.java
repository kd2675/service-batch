package com.service.batch.service.kospi;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
class NaverMarket {
    private static final String INDEX = "https://m.stock.naver.com/api/index/";
    private final RestClient client;

    NaverMarket() {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(1000);
        factory.setReadTimeout(2000);
        client = RestClient.builder().requestFactory(factory).build();
    }

    JsonNode index(String symbol) {
        return get(INDEX + symbol + "/basic");
    }

    JsonNode indicators() {
        return get(INDEX + "KOSPI/integration");
    }

    JsonNode prices(int page) {
        return get(INDEX + "KOSPI/price?pageSize=30&page=" + page);
    }

    JsonNode dollar() {
        return get("https://api.stock.naver.com/marketindex/exchange/FX_USDKRW").path("exchangeInfo");
    }

    private JsonNode get(String url) {
        return client.get().uri(url).retrieve().body(JsonNode.class);
    }
}
