package com.service.batch.hotdeal;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.StringJoiner;

/** Rebuild a store URL from known product paths and option IDs. Never follow the supplied URL. */
record PurchaseLink(String productKey, String url) {
    static PurchaseLink parse(String href) {
        if (href == null || href.length() > 2048) return null;
        try {
            URI uri = URI.create(href);
            String host = uri.getHost();
            if (!"https".equals(uri.getScheme()) || host == null || !host.equals(uri.getRawAuthority())
                    || !uri.equals(uri.normalize())) return null;
            String path = uri.getRawPath();
            String id = path.substring(path.lastIndexOf('/') + 1);
            String base = "https://" + host + path;
            String key;
            // Keep the existing five product identities used for de-duplication.
            // Additional supported stores supply a destination only.
            switch (host) {
                case "item.gmarket.co.kr" -> {
                    if (!"/Item".equalsIgnoreCase(path)) return null;
                    String number = parameter(uri, "goodscode");
                    if (number == null || !number.matches("[0-9]{1,19}")) return null;
                    key = "gmarket:" + number;
                    base = "https://item.gmarket.co.kr/Item?goodscode=" + number;
                }
                case "smartstore.naver.com", "m.smartstore.naver.com", "brand.naver.com", "m.brand.naver.com" -> {
                    if (!path.matches("/[A-Za-z0-9_-]{1,50}/products/[0-9]{1,19}")) return null;
                    key = "naver:" + id;
                }
                case "www.coupang.com" -> {
                    if (!path.matches("/vp/products/[0-9]{1,19}")) return null;
                    key = "coupang:" + id;
                    var options = new StringJoiner("&", "?", "").setEmptyValue("");
                    for (String name : new String[]{"itemId", "vendorItemId"}) {
                        String value = parameter(uri, name);
                        if (value == null) continue;
                        if (!value.matches("[0-9]{1,19}")) return new PurchaseLink(key, null);
                        options.add(name + "=" + value);
                    }
                    base += options;
                }
                case "gift.kakao.com" -> {
                    if (!path.matches("/product/[0-9]{1,19}")) return null;
                    key = "kakao:" + id;
                }
                case "www.11st.co.kr" -> {
                    if (!path.matches("/products/[0-9]{1,19}")) return null;
                    key = "11st:" + id;
                }
                case "www.lotteon.com" -> {
                    if (!path.matches("/p/product/LO[0-9]{1,19}")) return null;
                    String option = parameter(uri, "sitmNo");
                    if (option != null) {
                        if (!option.matches(id + "_[0-9]{1,19}")) return null;
                        base += "?sitmNo=" + option;
                    }
                    key = null;
                }
                case "product.29cm.co.kr", "www.29cm.co.kr" -> {
                    if (!path.matches("/catalog/[0-9]{1,19}")) return null;
                    key = null;
                }
                default -> { return null; }
            }
            return new PurchaseLink(key, uri.getRawFragment() == null ? base : null);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    // An absent parameter is optional. Reject ambiguous or empty values instead of guessing an option.
    private static String parameter(URI uri, String name) {
        if (uri.getRawQuery() == null) return null;
        String result = null;
        for (String part : uri.getRawQuery().split("&")) {
            int i = part.indexOf('=');
            String field = i < 0 ? part : part.substring(0, i);
            if (!name.equalsIgnoreCase(field)) continue;
            if (result != null || i < 0) return "";
            result = part.substring(i + 1);
        }
        return result;
    }

    static String checked(String href, String productKey) {
        var link = parse(href);
        if (link == null || productKey != null && !productKey.equals(link.productKey())) return null;
        return link.url();
    }

    // The Gold Box source and the buy button can be two views of the same SKU.
    // Only keep an observed URL that includes every option on the other one.
    static String goldBox(String source, String button, String productKey) {
        String original = checked(source, productKey);
        if (button == null || original == null) return original;
        String purchase = checked(button, productKey);
        if (purchase == null) return null;
        var fromSource = options(original);
        var fromButton = options(purchase);
        if (fromButton.containsAll(fromSource)) return purchase;
        return fromSource.containsAll(fromButton) ? original : null;
    }

    private static List<String> options(String url) {
        String query = URI.create(url).getRawQuery();
        return query == null ? List.of() : Arrays.asList(query.split("&"));
    }
}
