package com.service.batch.service.news.search;

import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public record RecentNewsQuery(String text, List<String> requiredTerms, int page, int size) {
    static final int MAX_WINDOW = 100;
    private static final Pattern TRAILING_PAGE = Pattern.compile("(?s)^(.+?)\\s+(-?\\d+)\\s+(-?\\d+)$");
    private static final Pattern QUOTED = Pattern.compile("(?s)^(['\"])(.*?)\\1(?:\\s+(-?\\d+)\\s+(-?\\d+))?$");
    public static RecentNewsQuery parse(String message) {
        String input = message.strip();
        String[] parts = input.split("\\s+", 2);
        if (parts.length < 2) {
            throw new IllegalArgumentException("Missing search text");
        }

        String text = parts[1].strip();
        int page = 0;
        int size = 5;
        boolean quoted = false;
        Matcher quotes = QUOTED.matcher(text);
        if (quotes.matches()) {
            quoted = true;
            text = quotes.group(2).strip();
            if (quotes.group(3) != null) {
                page = Integer.parseInt(quotes.group(3));
                size = Integer.parseInt(quotes.group(4));
            }
        } else if (text.startsWith("\"") || text.startsWith("'")) {
            throw new IllegalArgumentException("Invalid quoted search");
        } else {
            Matcher paging = TRAILING_PAGE.matcher(text);
            // Existing unquoted paging syntax has one search argument followed by page and size.
            if (paging.matches() && !paging.group(1).matches("(?s).*\\s.*")) {
                text = paging.group(1);
                page = Integer.parseInt(paging.group(2));
                size = Integer.parseInt(paging.group(3));
            }
        }

        List<String> terms = Arrays.stream(text.split(",", -1)).map(String::strip).toList();
        boolean explicit = quoted || text.contains(",");
        if (text.isBlank() || text.length() > 300 || terms.size() > 50
                || (explicit && terms.stream().anyMatch(String::isBlank))
                || page < 0 || size < 1 || size > 10 || (long) page * size > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Invalid news search or page");
        }
        return new RecentNewsQuery(text, explicit ? terms : List.of(), page, size);
    }

    boolean withinIndexWindow() {
        return ((long) page + 1) * size <= MAX_WINDOW;
    }

    List<String> databaseTerms() {
        return requiredTerms.isEmpty() ? List.of(text) : requiredTerms;
    }
}
