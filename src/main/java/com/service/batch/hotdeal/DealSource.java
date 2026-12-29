package com.service.batch.hotdeal;

import java.net.URI;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

enum DealSource {
    PPOMPPU("뽐뿌", "https://www.ppomppu.co.kr/rss.php?id=ppomppu", "/zboard/view.php?id=ppomppu&no=", true),
    CLIEN("클리앙", "https://www.clien.net/service/board/jirum", "/service/board/jirum/", false),
    DAMOANG("다모앙", "https://damoang.net/economy", "/economy/", false),
    ARCALIVE("아카라이브", "https://arca.live/b/hotdeal", "/b/hotdeal/", false),
    EOMISAE("어미새", "https://eomisae.co.kr/rt/rss", "/rt/", true),
    RULIWEB("루리웹", "https://bbs.ruliweb.com/market/board/1020/rss", "/market/board/1020/read/", true),
    QUASARZONE("퀘이사존", "https://quasarzone.com/bbs/qb_saleinfo", "/bbs/qb_saleinfo/views/", false);

    final String label;
    final URI feed;
    final boolean rss;
    private final String postPrefix;
    private final Pattern post;

    DealSource(String label, String url, String path, boolean rss) {
        this.label = label;
        this.feed = URI.create(url);
        this.rss = rss;
        postPrefix = "https://" + feed.getHost() + path;
        post = Pattern.compile(Pattern.quote(path) + "([0-9]{1,19})(?:[?&#].*)?");
    }

    static DealSource fromSlug(String slug) {
        try {
            return valueOf(slug.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException unknown) {
            return null; // Ignore affiliates and sources we haven't reviewed.
        }
    }

    String id(String href) {
        URI uri = feed.resolve(href);
        if (!feed.getHost().equalsIgnoreCase(uri.getHost()) || uri.getRawUserInfo() != null
                || uri.getPort() != -1 || !("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))) {
            return null;
        }
        String path = uri.getRawPath();
        if (this == PPOMPPU) {
            if (!"/zboard/view.php".equals(path) || uri.getRawQuery() == null) return null;
            String board = null;
            String number = null;
            for (String parameter : uri.getRawQuery().split("&")) {
                if (parameter.startsWith("id=")) {
                    if (board != null) return null;
                    board = parameter.substring(3);
                } else if (parameter.startsWith("no=")) {
                    if (number != null) return null;
                    number = parameter.substring(3);
                }
            }
            return "ppomppu".equals(board) && number != null && number.matches("[0-9]{1,19}") ? number : null;
        }
        Matcher matcher = post.matcher(path);
        return matcher.matches() ? matcher.group(1) : null;
    }

    String link(String id) {
        return postPrefix + id;
    }

    // Only accept a feed explicitly advertised by the board, on the same origin and board.
    boolean recognizesFeed(URI url) {
        if (!"https".equals(url.getScheme()) || !feed.getHost().equalsIgnoreCase(url.getHost())
                || url.getRawUserInfo() != null || url.getPort() != -1 || url.getFragment() != null) return false;
        String path = url.getRawPath();
        if (this == DAMOANG && "/bbs/rss.php".equals(path)) return "bo_table=economy".equals(url.getRawQuery());
        if (url.getRawQuery() != null) return false;
        String board = feed.getRawPath();
        return path.equals(board + "/rss") || path.equals(board + "/rss.xml")
                || path.equals(board + ".rss") || path.equals("/rss" + board)
                || this == CLIEN && path.equals("/service/rss/board/jirum");
    }
}
