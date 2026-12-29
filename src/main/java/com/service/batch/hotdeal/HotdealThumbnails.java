package com.service.batch.hotdeal;

import org.jsoup.nodes.Document;
import org.springframework.web.util.UriUtils;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Only use thumbnails already linked from a public deal card. Never fetch a supplied URL. */
final class HotdealThumbnails {
    private static final String ORIGIN = "https://ujudeal.com";
    private static final Pattern CARD = Pattern.compile("/deal/([0-9]{1,19})");
    private static final Pattern THUMB = Pattern.compile("/assets/thumb\\?u=([^&]+)(?:&c=1)?&w=(?:320|700)");
    private static final Pattern COUPANG = Pattern.compile("(?:thumbnail(?:[1-9]|1[0-9])|t[1-4][a-d])\\.coupangcdn\\.com");
    private static final Set<String> HOSTS = Set.of("cdn.ppomppu.co.kr", "cdn2.ppomppu.co.kr",
            "cdn3.ppomppu.co.kr", "cdn4.ppomppu.co.kr", "cdn5.ppomppu.co.kr", "i1.ruliweb.com",
            "i2.ruliweb.com", "i3.ruliweb.com", "contents.lotteon.com", "item.elandrs.com",
            "st.kakaocdn.net", "asset.cjthemarket.com", "shopping.toss.im", "image.shoplive.cloud");

    static Map<String, String> cards(Document document) {
        var cards = document.select("a.deal-thumb-link[href]");
        var images = new HashMap<String, String>();
        for (var card : cards) {
            var id = CARD.matcher(card.attr("href"));
            var img = card.selectFirst("img[src]");
            if (!id.matches() || img == null) continue;
            var owner = card.closest("article.deal-card[data-id]");
            if (owner != null && !id.group(1).equals(owner.attr("data-id"))) continue;
            String src = img.attr("src");
            String url = checked(src.startsWith("/assets/thumb?") ? ORIGIN + src : src);
            if (url != null) images.putIfAbsent(id.group(1), url);
        }
        return images;
    }

    static String checked(String url) {
        if (url == null || url.length() > 1024 || !url.matches("[a-zA-Z0-9%._:/?&=+~-]+")) return null;
        try {
            String raw = url;
            if (url.startsWith(ORIGIN + "/")) {
                var thumb = THUMB.matcher(url.substring(ORIGIN.length()));
                if (!thumb.matches()) return null;
                raw = UriUtils.decode(thumb.group(1), StandardCharsets.UTF_8);
            }
            URI image = URI.create(raw);
            if (!"https".equals(image.getScheme()) || !allowedHost(image)
                    || image.getPort() != -1 || image.getRawUserInfo() != null || image.getFragment() != null
                    || !image.getRawPath().matches("(?i)/[a-z0-9_./%~-]+\\.(jpe?g|png|webp|gif)")
                    || image.getPath().contains("..") || image.getPath().contains("\\")
                    || (image.getRawQuery() != null && !image.getRawQuery().matches("w=[0-9]{1,4}"))) return null;
            return url;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static boolean allowedHost(URI image) {
        String host = image.getHost();
        return host != null && (HOSTS.contains(host) || COUPANG.matcher(host).matches()
                && image.getRawPath().startsWith("/thumbnails/remote/"));
    }

    private HotdealThumbnails() {}
}
