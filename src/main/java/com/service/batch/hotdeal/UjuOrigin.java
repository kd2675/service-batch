package com.service.batch.hotdeal;

import java.net.URI;

/** A verified discovery link is evidence only. It is never a new collection endpoint. */
record UjuOrigin(String site, String url) {
    static final String GOLD_BOX = "COUPANG_GOLD";
    static final String GOLD_BOX_LABEL = "쿠팡 골드박스";

    String postKey() {
        var board = DealSource.fromSlug(site);
        return board == null ? null : site + ":" + board.id(url);
    }

    static UjuOrigin verified(String label, String href) {
        var origin = fromUrl(href);
        return origin != null && Deal.origin(origin.site()).equals(label.strip()) ? origin : null;
    }

    static UjuOrigin fromUrl(String href) {
        if (href == null || href.length() > 2048) return null;
        try {
            URI uri = URI.create(href);
            if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                    || uri.getPort() != -1 || uri.getRawFragment() != null || !uri.normalize().equals(uri)) return null;
            String path = uri.getRawPath();
            if ("www.coupang.com".equalsIgnoreCase(uri.getHost()) && path.matches("/vp/products/[0-9]{1,19}")) {
                return new UjuOrigin(GOLD_BOX, "https://www.coupang.com" + path);
            }
            for (var board : DealSource.values()) {
                if (!board.feed.getHost().equalsIgnoreCase(uri.getHost())) continue;
                String id = board.id(href);
                if (id != null) return new UjuOrigin(board.name(), board.link(id));
            }
        } catch (IllegalArgumentException invalid) {
            return null;
        }
        return null;
    }
}
