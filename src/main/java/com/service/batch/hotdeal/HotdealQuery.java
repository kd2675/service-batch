package com.service.batch.hotdeal;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

record HotdealQuery(List<String> terms, int page, int size) {
    static final int WINDOW = 100;
    private static final Pattern PAGE = Pattern.compile("(?:(.+) )?(-?\\d+) (-?\\d+)");
    private static final Pattern API_PAGE = Pattern.compile("(\\S+) (-?\\d+)");
    private static final Pattern SPACES = Pattern.compile("(?U)\\s+");

    HotdealQuery {
        if (page < 0 || size < 1 || size > 10 || ((long) page + 1) * size > WINDOW)
            throw new IllegalArgumentException("Invalid page");
        terms = List.copyOf(terms);
    }

    static String clean(String input) {
        if (input.length() > 512) throw new IllegalArgumentException("Input too long");
        return SPACES.matcher(Normalizer.normalize(input, Normalizer.Form.NFKC)).replaceAll(" ").strip();
    }

    static HotdealQuery parse(String input, boolean legacyApi) {
        String text = clean(input);
        int page = 0;
        int size = 5;
        var paging = PAGE.matcher(text);
        var legacy = API_PAGE.matcher(text);
        if (paging.matches()) {
            text = paging.group(1) == null ? "" : paging.group(1);
            page = Integer.parseInt(paging.group(2));
            size = Integer.parseInt(paging.group(3));
        } else if (legacyApi && legacy.matches()) {
            text = legacy.group(1);
            page = Integer.parseInt(legacy.group(2));
        }
        if (text.isEmpty()) return new HotdealQuery(List.of(), page, size);
        return new HotdealQuery(keywords(unquote(text)), page, size);
    }

    static String unquote(String text) {
        if (!text.startsWith("\"") && !text.startsWith("'")) return text;
        if (text.length() < 2 || text.charAt(0) != text.charAt(text.length() - 1))
            throw new IllegalArgumentException("Unclosed quote");
        return text.substring(1, text.length() - 1).strip();
    }

    static List<String> keywords(String text) {
        if (text.length() > 255 || text.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("Invalid keyword");
        String[] parts = text.toLowerCase(Locale.ROOT).split(",", -1);
        if (parts.length > 8) throw new IllegalArgumentException("Too many keywords");
        var terms = Arrays.stream(parts)
                .map(String::strip).distinct().sorted().toList();
        if (terms.contains("")) throw new IllegalArgumentException("Invalid keyword");
        return terms;
    }

    static List<String> storedKeywords(String text) {
        if (text == null) return List.of();
        try {
            return keywords(clean(text));
        } catch (IllegalArgumentException invalidLegacyRule) {
            return List.of();
        }
    }

    static String provider(String term) {
        return switch (term) {
            case "핫딜시트", "sheet" -> Deal.SHEET;
            case "우주딜", "uju" -> Deal.UJU;
            default -> "";
        };
    }

    static String source(String term) {
        if (UjuOrigin.GOLD_BOX_LABEL.equals(term) || "쿠팡골드박스".equals(term)
                || UjuOrigin.GOLD_BOX.equalsIgnoreCase(term)) return UjuOrigin.GOLD_BOX;
        if ("미확인".equals(term)) return Deal.UJU;
        for (DealSource site : DealSource.values()) {
            if (site.label.equals(term) || site.name().equalsIgnoreCase(term)) return site.name();
        }
        return "";
    }

    static boolean matches(Deal item, List<String> terms) {
        return !terms.isEmpty() && terms.stream().allMatch(term -> {
            String ledger = provider(term);
            if (!ledger.isEmpty()) return item.provider().equals(ledger);
            String board = source(term);
            if (!board.isEmpty()) return item.source().equals(board);
            return item.title().toLowerCase(Locale.ROOT).contains(term)
                    || item.merchant().equalsIgnoreCase(term) || item.category().equalsIgnoreCase(term);
        });
    }
}
