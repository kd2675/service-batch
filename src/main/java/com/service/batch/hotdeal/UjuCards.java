package com.service.batch.hotdeal;

import org.jsoup.Jsoup;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

/** Parse the one public list once. The speed table and purchase buttons are not source evidence. */
record UjuCards(Map<String, UjuOrigin> origins, Map<String, String> thumbnails) {
    static UjuCards parse(String html) {
        var document = Jsoup.parse(html);
        var cards = document.select("article.deal-card[data-id]");
        if (cards.isEmpty() && document.selectFirst("a.deal-thumb-link[href]") == null) {
            throw new IllegalArgumentException("No deal cards");
        }
        var origins = new HashMap<String, UjuOrigin>();
        var conflicts = new HashSet<String>();
        for (var card : cards) {
            String id = card.attr("data-id");
            if (!id.matches("[0-9]{1,19}")) continue;
            var links = card.select("a.deal-title-link[href],a.deal-thumb-link[href]");
            if (links.isEmpty() || !links.stream().allMatch(a -> a.attr("href").equals("/deal/" + id))) continue;
            var sources = card.select("a.source[href]");
            if (sources.size() != 1) continue;
            var origin = UjuOrigin.verified(card.attr("data-source"), sources.first().attr("href"));
            if (origin == null) continue;
            var previous = origins.putIfAbsent(id, origin);
            if (previous != null && !previous.equals(origin)) conflicts.add(id);
        }
        conflicts.forEach(origins::remove);
        return new UjuCards(Map.copyOf(origins), HotdealThumbnails.cards(document));
    }

    Deal enrich(Deal item, boolean includeOrigins, boolean includeImages) {
        if (!Deal.UJU.equals(item.provider())) return item;
        var result = includeOrigins ? item.withOrigin(origins.get(item.key())) : item;
        return includeImages ? result.withThumbnail(thumbnails.get(item.key())) : result;
    }
}
