package com.service.batch.service.news.search;

import com.service.batch.database.crawling.dto.NewsHeadline;
import org.jsoup.parser.Parser;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.regex.Pattern;

/** Group reprints before computing collection gaps, keyword counts or representative links. */
record TrendHeadlines(List<Entry> articles, LocalDateTime latestPublication) {
    private static final Pattern TAG = Pattern.compile("(?i)</?b>");
    private static final Pattern PUNCTUATION = Pattern.compile(
            "[^\\p{L}\\p{N}+%&:.-]|(?<![0-9])[:.]|[.:](?![0-9])");
    private static final Pattern TRACKING = Pattern.compile("(?i)(?:utm_[a-z0-9_]+|gclid|fbclid)=.*");

    record Entry(NewsHeadline source, String title, String normalized) {}

    // The query sorts by publication time and ID, newest first. A late row may join two
    // groups already seen via different feeds. Resolve all groups before counting either.
    static TrendHeadlines distinct(List<NewsHeadline> rows, LocalDateTime split, TrendDictionary dictionary) {
        List<Entry> entries = new ArrayList<>(rows.size());
        var titles = new HashMap<String, Integer>();
        var links = new HashMap<String, Integer>();
        int[] parent = new int[rows.size()];
        int boundary = rows.size();
        for (NewsHeadline row : rows) {
            if (row.title() == null || row.published() == null) continue;
            String title = TrendDictionary.cleanTitle(TAG.matcher(Parser.unescapeEntities(row.title(), false)).replaceAll(""));
            String normalized = dictionary.normalize(title);
            String key = PUNCTUATION.matcher(normalized.replace('−', '-')).replaceAll("");
            if (key.isEmpty()) continue;

            int id = entries.size();
            if (split != null && row.published().isBefore(split)) boundary = Math.min(boundary, id);
            entries.add(new Entry(row, title, normalized));
            parent[id] = id;
            join(parent, id, titles.putIfAbsent(key, id), boundary);
            if (row.link() != null && !row.link().isBlank()) {
                join(parent, id, links.putIfAbsent(linkKey(row.link()), id), boundary);
            }
        }
        List<Entry> result = new ArrayList<>();
        for (int id = 0; id < entries.size(); id++) {
            if (parent[id] == id) result.add(entries.get(id));
        }
        return new TrendHeadlines(result, entries.isEmpty() ? null : entries.getFirst().source().published());
    }

    Duration longestGap() {
        Duration longest = Duration.ZERO;
        for (int i = 1; i < articles.size(); i++) {
            var gap = Duration.between(articles.get(i).source().published(), articles.get(i - 1).source().published());
            if (gap.compareTo(longest) > 0) longest = gap;
        }
        return longest;
    }

    private static int root(int[] parent, int id) {
        while (parent[id] != id) {
            parent[id] = parent[parent[id]];
            id = parent[id];
        }
        return id;
    }

    private static void join(int[] parent, int id, Integer other, int boundary) {
        if (other == null) return;
        int a = root(parent, id);
        int b = root(parent, other);
        // Prefer the previous window to avoid artificial growth. Within it, retain the newest.
        int newer = Math.min(a, b);
        int older = Math.max(a, b);
        if (newer < boundary && older >= boundary) parent[newer] = older;
        else parent[older] = newer;
    }

    private static String linkKey(String link) {
        String url = link.strip();
        int start = url.indexOf('?');
        int fragment = url.indexOf('#');
        if (start < 0 || (fragment >= 0 && fragment < start)) return url;
        int end = fragment < 0 ? url.length() : fragment;
        var fields = new ArrayList<String>();
        for (String field : url.substring(start + 1, end).split("&")) {
            if (!TRACKING.matcher(field).matches()) fields.add(field);
        }
        return url.substring(0, start) + (fields.isEmpty() ? "" : "?" + String.join("&", fields)) + url.substring(end);
    }
}
