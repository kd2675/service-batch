package com.service.batch.service.market;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

import java.nio.charset.StandardCharsets;

record MacroChart(Document document, JsonNode dates, JsonNode values) {
    private static final ObjectMapper JSON = new ObjectMapper();

    static MacroChart daily(byte[] page, String key, String name, String label) {
        var document = Jsoup.parse(new String(page, StandardCharsets.UTF_8));
        var section = document.selectFirst("section#" + key + "[data-asof]");
        var script = document.selectFirst("script#mcData[type=application/json]");
        if (section == null || !name.equals(section.attr("data-name")) || script == null) throw new MarketCache.MissingQuote();
        JsonNode chart;
        try {
            chart = JSON.readTree(script.data()).path(key);
        } catch (JsonProcessingException invalid) {
            throw new MarketCache.MissingQuote();
        }
        var dates = chart.path("labels");
        var series = chart.path("datasets").path(0);
        var values = series.path("data");
        if (!"d".equals(chart.path("freq").asText()) || !label.equals(series.path("label").asText())
                || !dates.isArray() || dates.isEmpty() || !values.isArray() || dates.size() != values.size()
                || !section.attr("data-asof").equals(dates.path(dates.size() - 1).asText())) {
            throw new MarketCache.MissingQuote();
        }
        return new MacroChart(document, dates, values);
    }
}
