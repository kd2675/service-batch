package com.service.batch.service.news.search;

import java.net.URI;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

public final class NewsLink {
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("MM/dd HH:mm");

    private NewsLink() {}

    public static String host(String link) {
        if (link == null || !link.matches("https?://[^\\s<>\\\\]+")) return "";
        try {
            String host = URI.create(link).getHost();
            return host == null ? "" : host.toLowerCase(Locale.ROOT).replaceFirst("^www\\.", "");
        } catch (IllegalArgumentException ex) {
            return "";
        }
    }

    static String publisher(String link, String company) {
        String host = host(link);
        if (host.equals("naver.com") || host.endsWith(".naver.com")) {
            var outlet = NAVER_OUTLET.matcher(link);
            if (outlet.find()) return "naver:" + outlet.group(1);
        }
        if (company != null && !company.isBlank() && !"naverApi".equalsIgnoreCase(company)) {
            return company.strip().toLowerCase(Locale.ROOT);
        }
        return host;
    }

    private static final java.util.regex.Pattern NAVER_OUTLET = java.util.regex.Pattern.compile(
            "(?:/article/|[?&]oid=)([0-9]{3})(?:[/&?#]|$)");

    public static String format(LocalDateTime date, String title, String link) {
        String safe = title.replaceAll("[\\[\\]\\\\@`*|\\r\\n]", " ").strip();
        String text = DATE.format(date) + " ";
        if (host(link).isEmpty()) return text + safe;
        return text + "[" + safe + "](" + link.replace("(", "%28").replace(")", "%29") + ")";
    }
}
