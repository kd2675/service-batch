package com.service.batch.service.news.search;

import com.service.batch.database.crawling.dto.NewsHeadline;
import com.service.batch.database.crawling.repository.NewsREP;
import com.service.batch.service.ReportCache;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.parser.Parser;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@Slf4j
public class NewsTrends {
    private static final Pattern PREFIX = Pattern.compile("^([〈【\\[].*?[〉】\\]]\\s*)+");
    private static final Pattern TAG = Pattern.compile("</?[bB]>");
    private static final Pattern PUNCTUATION = Pattern.compile("[^가-힣A-Z0-9+%:.-]|(?<![0-9])[:.]|[.:](?![0-9])");
    private static final Pattern NUMBER_WORD = Pattern.compile("[0-9]+(?:[A-Z]+[0-9]*|차전지|세대|분기|차산업|호선|차원)");
    private static final Pattern WORD = Pattern.compile("[가-힣A-Za-z0-9]{2,24}");
    private static final Pattern ACRONYM = Pattern.compile("[A-Z][A-Z0-9]+");
    private static final Pattern PARTICLE = Pattern.compile("(?<=[가-힣A-Z0-9]{2})(에서|으로|에게|까지|부터|은|는|이|가|을|를|의|에|와|과)$");
    private static final Set<String> STOP = Set.of("속보", "포토", "종합", "영상", "단독", "뉴스", "기자", "사진",
            "오늘", "내일", "지난", "올해", "내년", "이번", "최근", "관련", "위한", "통해", "대한", "전국",
            "진행", "발표", "개최", "추진", "지원", "체결", "강화", "공개", "최대", "최초", "기준", "시작",
            "한다", "했다", "있다", "없다", "된다", "우리", "이상", "이후", "한국", "서울", "대상", "대비");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM/dd HH:mm");
    private final NewsREP news;
    private final ReportCache<String> cache = new ReportCache<>(2, Duration.ofMinutes(2));

    public String issues() {
        return load(false);
    }

    public String rising() {
        return load(true);
    }

    private String load(boolean rising) {
        LocalDateTime now = LocalDateTime.now(ZoneId.of("Asia/Seoul"));
        try {
            return cache.get(rising ? "rising" : "issues",
                    () -> summarize(news.headlines(now.minusHours(rising ? 6 : 24), now), now, rising));
        } catch (RuntimeException e) {
            log.warn("뉴스 동향 조회 실패", e);
            return "뉴스 동향을 조회하지 못했습니다. 잠시 후 다시 시도해 주세요.";
        }
    }

    // The repository supplies newest-first rows. Count a headline once, even across feeds.
    static String summarize(List<NewsHeadline> rows, LocalDateTime now, boolean rising) {
        var current = new HashMap<String, Topic>();
        var previous = new HashMap<String, Integer>();
        var before = new Seen();
        var recent = new Seen();
        var split = now.minusHours(3);
        String header = (rising ? "**급상승 · 직전 3시간 → 최근 3시간**" : "**주요 이슈 · 최근 24시간**")
                + " · " + TIME.format(now) + " KST\n";
        if (rows.isEmpty() || (rising && rows.getFirst().published().isBefore(split))) {
            return header + "최근 수집 기사가 없어 집계할 수 없습니다.";
        }
        if (rising && rows.getFirst().published().isBefore(now.minusHours(1))) {
            return header + "최근 1시간 기사 없음 · 수집 지연 가능성으로 비교를 보류합니다.";
        }
        if (rising && rows.getLast().published().isBefore(split)) {
            Duration gap = Duration.ZERO;
            LocalDateTime last = now;
            for (NewsHeadline row : rows) {
                Duration interval = Duration.between(row.published(), last);
                if (interval.compareTo(gap) > 0) gap = interval;
                last = row.published();
            }
            if (gap.compareTo(Duration.ofHours(3)) >= 0) {
                return header + "기사 공백이 3시간 이상입니다. 수집 상태 확인 전까지 비교를 보류합니다.";
            }
            if (gap.compareTo(Duration.ofMinutes(90)) >= 0) header += "기사 공백 90분 이상 · 비교 시 주의\n";
        }
        if (rows.getFirst().published().isBefore(now.minusHours(1))) {
            header += "최근 기사 " + TIME.format(rows.getFirst().published()) + " · 수집 지연 가능\n";
        }
        // Only merge an inflected form when the base word actually occurs in this sample.
        Set<String> vocabulary = new HashSet<>();
        for (NewsHeadline row : rows) {
            var tokens = WORD.matcher(row.title().toUpperCase(Locale.ROOT));
            while (tokens.find()) vocabulary.add(tokens.group());
        }
        // Count the older interval first so reprints cannot displace the original article.
        int boundary = rows.size();
        while (rising && boundary > 0 && rows.get(boundary - 1).published().isBefore(split)) boundary--;
        for (NewsHeadline row : rows.subList(boundary, rows.size())) {
            String title = clean(row.title());
            String key = titleKey(title);
            if (key.isEmpty() || !before.accept(key, row.link())) continue;
            keywords(title, vocabulary).forEach(word -> previous.merge(word, 1, Integer::sum));
        }
        for (NewsHeadline row : rows.subList(0, boundary)) {
            String title = clean(row.title());
            String key = titleKey(title);
            if (key.isEmpty() || before.titles.contains(key) || before.links.contains(row.link())) continue;
            if (!recent.accept(key, row.link())) continue;
            var words = keywords(title, vocabulary);
            String host = NewsLink.publisher(row.link(), row.company());
            for (String word : words) {
                var topic = current.computeIfAbsent(word, w -> new Topic(w, new NewsHeadline(title, row.link(), row.published())));
                topic.titles.add(key);
                if (!host.isBlank()) topic.hosts.add(host);
            }
        }
        if (rising && previous.isEmpty()) return header + "직전 3시간의 비교 자료가 부족합니다.";
        if (rising && (before.titles.size() < 3 || recent.titles.size() < 3)) {
            if (current.isEmpty()) return header + "집계 기준을 충족하는 키워드가 없습니다.";
            header += "표본 부족 가능 · 직전 " + before.titles.size() + "건 / 최근 " + recent.titles.size() + "건\n";
        }
        var ranked = current.values().stream()
                .filter(t -> t.count() >= (rising ? 3 : 2) && t.count() > previous.getOrDefault(t.word, 0))
                .sorted(Comparator.<Topic>comparingInt(t -> t.count() - previous.getOrDefault(t.word, 0)).reversed()
                        .thenComparing(Comparator.comparingInt((Topic t) -> t.hosts.size()).reversed())
                        .thenComparing(t -> t.word)).toList();
        var selected = new ArrayList<Topic>();
        StringBuilder out = new StringBuilder(header);
        for (Topic t : ranked) {
            if (selected.stream().anyMatch(t::overlaps)) continue;
            selected.add(t);
            out.append(selected.size()).append(". **").append(t.word).append("** ");
            if (rising) out.append(previous.getOrDefault(t.word, 0)).append(" → ");
            out.append(t.count()).append("건 · ").append(NewsLink.format(t.latest.published(), t.latest.title(), t.latest.link())).append("\n");
            if (selected.size() == 10) break;
        }
        if (selected.isEmpty()) return header + "집계 기준을 충족하는 키워드가 없습니다.";
        return out.append("수집 기사 제목 기준 · 중복 제목 및 링크 제외").toString();
    }

    private static String titleKey(String title) {
        return PUNCTUATION.matcher(title.toUpperCase(Locale.ROOT).replace('−', '-')).replaceAll("");
    }

    private static String clean(String raw) {
        String plain = Parser.unescapeEntities(TAG.matcher(raw).replaceAll(""), false);
        return PREFIX.matcher(plain).replaceFirst("").strip();
    }

    private static final class Seen {
        final Set<String> titles = new HashSet<>();
        final Set<String> links = new HashSet<>();

        boolean accept(String title, String link) {
            if (titles.contains(title) || links.contains(link)) return false;
            titles.add(title);
            if (link != null && !link.isBlank()) links.add(link);
            return true;
        }
    }

    private static Set<String> keywords(String title, Set<String> vocabulary) {
        var words = new HashSet<String>();
        var matcher = WORD.matcher(title.toUpperCase(Locale.ROOT));
        while (matcher.find()) {
            String base = PARTICLE.matcher(matcher.group()).replaceFirst("");
            boolean technical = ACRONYM.matcher(base).matches() || NUMBER_WORD.matcher(base).matches();
            String word = technical || vocabulary.contains(base) ? base : matcher.group();
            if (!STOP.contains(word) && (!Character.isDigit(word.charAt(0)) || NUMBER_WORD.matcher(word).matches())) words.add(word);
        }
        return words;
    }

    private static class Topic {
        final String word;
        final NewsHeadline latest;
        final Set<String> titles = new HashSet<>();
        final Set<String> hosts = new HashSet<>();

        Topic(String word, NewsHeadline latest) {
            this.word = word;
            this.latest = latest;
        }

        int count() {
            return titles.size();
        }

        boolean overlaps(Topic other) {
            return titles.stream().filter(other.titles::contains).count() >= count() * 0.8;
        }
    }
}
