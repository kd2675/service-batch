package com.service.batch.hotdeal;

import org.jsoup.Jsoup;

import java.net.URI;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

/** Parse the one public list once. The speed table and purchase buttons are not source evidence. */
record UjuCards(Map<String, UjuOrigin> origins, Map<String, String> thumbnails, Map<String, String> products) {
    static UjuCards parse(String html) {
        var document = Jsoup.parse(html);
        var cards = document.select("article.deal-card[data-id]");
        if (cards.isEmpty() && document.selectFirst("a.deal-thumb-link[href]") == null) {
            throw new IllegalArgumentException("No deal cards");
        }
        var origins = new HashMap<String, UjuOrigin>();
        var products = new HashMap<String, String>();
        var conflictingProducts = new HashSet<String>();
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
            var buttons = card.select("a.btn-buy[href]");
            String product = UjuOrigin.GOLD_BOX.equals(origin.site()) ? productKey(origin.url())
                    : buttons.size() == 1 ? productKey(buttons.first().attr("href")) : null;
            if (product != null && !product.equals(products.computeIfAbsent(id, ignored -> product))) {
                conflictingProducts.add(id);
            }
        }
        conflicts.forEach(origins::remove);
        products.keySet().retainAll(origins.keySet());
        conflictingProducts.forEach(products::remove);
        return new UjuCards(Map.copyOf(origins), HotdealThumbnails.cards(document), Map.copyOf(products));
    }

    // Derive only an ID from direct store links. Never request a URL or retain referral parameters.
    static String productKey(String href) {
        if (href == null || href.length() > 2048) return null;
        try {
            URI url = URI.create(href);
            if (!"https".equals(url.getScheme()) || url.getHost() == null || url.getRawUserInfo() != null
                    || url.getPort() != -1 || !url.equals(url.normalize())) return null;
            String path = url.getRawPath();
            String id = path.substring(path.lastIndexOf('/') + 1);
            return switch (url.getHost()) {
                case "item.gmarket.co.kr" -> {
                    if (!"/Item".equalsIgnoreCase(path) || url.getRawQuery() == null) yield null;
                    String number = null;
                    for (String part : url.getRawQuery().split("&")) {
                        if (!part.regionMatches(true, 0, "goodscode=", 0, 10)) continue;
                        if (number != null || !part.substring(10).matches("[0-9]{1,19}")) yield null;
                        number = part.substring(10);
                    }
                    yield number == null ? null : "gmarket:" + number;
                }
                case "smartstore.naver.com", "m.smartstore.naver.com", "brand.naver.com", "m.brand.naver.com" ->
                        path.matches("/[A-Za-z0-9_-]{1,50}/products/[0-9]{1,19}") ? "naver:" + id : null;
                case "www.coupang.com" -> path.matches("/vp/products/[0-9]{1,19}") ? "coupang:" + id : null;
                case "gift.kakao.com" -> path.matches("/product/[0-9]{1,19}") ? "kakao:" + id : null;
                case "www.11st.co.kr" -> path.matches("/products/[0-9]{1,19}") ? "11st:" + id : null;
                default -> null;
            };
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    Deal enrich(Deal item, boolean includeOrigins, boolean includeImages) {
        if (!Deal.UJU.equals(item.provider())) return item;
        var result = includeOrigins ? item.withOrigin(origins.get(item.key())).withProduct(products.get(item.key())) : item;
        return includeImages ? result.withThumbnail(thumbnails.get(item.key())) : result;
    }
}
