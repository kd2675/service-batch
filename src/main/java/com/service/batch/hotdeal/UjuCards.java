package com.service.batch.hotdeal;

import org.jsoup.Jsoup;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

/** Parse the one public list once. The speed table and purchase buttons are not source evidence. */
record UjuCards(Map<String, UjuOrigin> origins, Map<String, String> thumbnails,
                Map<String, String> products, Map<String, String> purchases) {
    static UjuCards parse(String html) {
        var document = Jsoup.parse(html);
        var cards = document.select("article.deal-card[data-id]");
        if (cards.isEmpty() && document.selectFirst("a.deal-thumb-link[href]") == null) {
            throw new IllegalArgumentException("No deal cards");
        }
        var origins = new HashMap<String, UjuOrigin>();
        var products = new HashMap<String, String>();
        var purchases = new HashMap<String, String>();
        var conflictingLinks = new HashSet<String>();
        var conflictingProducts = new HashSet<String>();
        var conflicts = new HashSet<String>();
        for (var card : cards) {
            String id = card.attr("data-id");
            if (!id.matches("[0-9]{1,19}")) continue;
            var links = card.select("a.deal-title-link[href],a.deal-thumb-link[href]");
            if (links.isEmpty() || !links.stream().allMatch(a -> a.attr("href").equals("/deal/" + id))) continue;
            var sources = card.select("a.source[href]");
            if (sources.size() != 1) continue;
            String source = sources.first().attr("href");
            var origin = UjuOrigin.verified(card.attr("data-source"), source);
            if (origin == null) continue;
            var previous = origins.putIfAbsent(id, origin);
            if (previous != null && !previous.equals(origin)) conflicts.add(id);
            var buttons = card.select("a.btn-buy[href]");
            String button = buttons.size() == 1 ? buttons.first().attr("href") : null;
            boolean gold = UjuOrigin.GOLD_BOX.equals(origin.site());
            String product = productKey(gold ? origin.url() : button);
            String purchase = gold ? PurchaseLink.goldBox(source, button, product) : PurchaseLink.checked(button, product);
            if (buttons.size() > 1 || purchase == null && button != null) conflictingLinks.add(id);
            if (purchase != null) {
                String prior = purchases.putIfAbsent(id, purchase);
                if (prior != null && !prior.equals(purchase)) conflictingLinks.add(id);
            }
            if (product != null && !product.equals(products.computeIfAbsent(id, ignored -> product))) {
                conflictingProducts.add(id);
            }
        }
        conflicts.forEach(origins::remove);
        products.keySet().retainAll(origins.keySet());
        conflictingProducts.forEach(products::remove);
        purchases.keySet().retainAll(origins.keySet());
        conflictingProducts.forEach(purchases::remove);
        conflictingLinks.forEach(purchases::remove);
        return new UjuCards(Map.copyOf(origins), HotdealThumbnails.cards(document),
                Map.copyOf(products), Map.copyOf(purchases));
    }

    static String productKey(String href) {
        var link = PurchaseLink.parse(href);
        return link == null ? null : link.productKey();
    }

    Deal enrich(Deal item, boolean includeOrigins, boolean includeImages) {
        if (!Deal.UJU.equals(item.provider())) return item;
        var result = includeOrigins ? item.withOrigin(origins.get(item.key())).withProduct(products.get(item.key()))
                .withPurchase(purchases.get(item.key())) : item;
        return includeImages ? result.withThumbnail(thumbnails.get(item.key())) : result;
    }
}
