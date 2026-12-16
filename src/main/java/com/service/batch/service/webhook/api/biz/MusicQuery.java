package com.service.batch.service.webhook.api.biz;

import java.text.Normalizer;
import java.util.regex.Pattern;

record MusicQuery(String text, int page, int size) {
    static final String USAGE = "사용법 `$음악검색 가수 노래 제목` 또는 `$음악검색 '노래 제목' 0 5` (페이지 0부터, 1~10곡)";
    private static final Pattern PAGING = Pattern.compile("(.+) ([+-]?[0-9]+) ([+-]?[0-9]+)");

    static MusicQuery parse(String message) {
        String line = Normalizer.normalize(message, Normalizer.Form.NFKC)
                .replaceAll("(?U)\\s+", " ").strip();
        int separator = line.indexOf(' ');
        if (separator < 0) throw new IllegalArgumentException(USAGE);
        String text = line.substring(separator + 1);
        int page = 0;
        int size = 5;
        var paging = PAGING.matcher(text);
        if (paging.matches()) {
            text = paging.group(1);
            page = Integer.parseInt(paging.group(2));
            size = Integer.parseInt(paging.group(3));
        }
        char opening = text.charAt(0);
        char closing = switch (opening) {
            case '‘' -> '’';
            case '“' -> '”';
            default -> opening;
        };
        if ("'\"‘“".indexOf(opening) >= 0) {
            if (text.length() < 2 || text.charAt(text.length() - 1) != closing) {
                throw new IllegalArgumentException(USAGE);
            }
            text = text.substring(1, text.length() - 1).strip();
        }
        if (text.isBlank() || text.length() > 300 || page < 0 || page == Integer.MAX_VALUE || size < 1 || size > 10) {
            throw new IllegalArgumentException(USAGE);
        }
        return new MusicQuery(text, page, size);
    }
}
