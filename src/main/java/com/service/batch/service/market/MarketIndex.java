package com.service.batch.service.market;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;

public enum MarketIndex {
    KOSPI("KOSPI", "코스피", "코스피", "Asia/Seoul", "domestic/index/KOSPI/total"),
    NASDAQ(".IXIC", "나스닥 종합", "나스닥", "America/New_York", "worldstock/index/.IXIC"),
    VIX(".VIX", "미국 공포지수", "VIX", "America/New_York", "worldstock/index/.VIX"),
    VKOSPI("VKOSPI", "코스피 공포지수", "VKOSPI", "Asia/Seoul", "https://macrodashboard.net/indicators/vkospi");

    final String symbol;
    final String label;
    final String keyword;
    final ZoneId zone;
    final String source;

    MarketIndex(String symbol, String label, String keyword, String zone, String path) {
        this.symbol = symbol;
        this.label = label;
        this.keyword = keyword;
        this.zone = ZoneId.of(zone);
        this.source = path.startsWith("https://") ? path : "https://m.stock.naver.com/" + path;
    }

    LocalDate tradingDay(JsonNode row) {
        String timestamp = row.path("localTradedAt").asText();
        return timestamp.length() == 10 ? LocalDate.parse(timestamp)
                : OffsetDateTime.parse(timestamp).atZoneSameInstant(zone).toLocalDate();
    }
}
