package com.service.batch.service.news.search;

import com.service.batch.database.crawling.dto.NewsHeadline;
import com.service.batch.database.crawling.repository.NewsREP;
import com.service.batch.service.ReportCache;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.function.SingletonSupplier;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class NewsTrends {
    private static final SingletonSupplier<TrendDictionary> DICTIONARY = SingletonSupplier.of(TrendDictionary::new);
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
        var split = now.minusHours(3);
        var dictionary = DICTIONARY.obtain();
        var headlines = TrendHeadlines.distinct(rows, rising ? split : null, dictionary);
        String header = (rising ? "**급상승 · 직전 3시간 → 최근 3시간**" : "**주요 이슈 · 최근 24시간**")
                + " · " + TIME.format(now) + " KST\n";
        var articles = headlines.articles();
        if (articles.isEmpty() || (rising && headlines.latestPublication().isBefore(split))) {
            return header + "최근 수집 기사가 없어 집계할 수 없습니다.";
        }
        var latest = articles.getFirst().source().published();
        var hourAgo = now.minusHours(1);
        if (rising) {
            if (latest.isBefore(split)) {
                return header + "최근 3시간 기사가 모두 직전 구간과 중복되어 비교를 보류합니다.";
            }
            if (headlines.latestPublication().isBefore(hourAgo)) {
                return header + "최근 1시간 기사 없음 · 수집 지연 가능성으로 비교를 보류합니다.";
            }
            if (latest.isBefore(hourAgo)) {
                return header + "중복 제외 후 최근 1시간 신규 기사가 없어 비교를 보류합니다.";
            }
            if (!articles.getLast().source().published().isBefore(split)) {
                return header + "직전 3시간의 비교 자료가 부족합니다.";
            }
            Duration gap = headlines.longestGap();
            if (gap.compareTo(Duration.ofHours(3)) >= 0) {
                return header + "중복 제외 후 기사 공백이 3시간 이상입니다. 비교를 보류합니다.";
            }
            if (gap.compareTo(Duration.ofMinutes(90)) >= 0) header += "중복 제외 후 기사 공백 90분 이상 · 비교 시 주의\n";
        } else if (latest.isBefore(hourAgo)) {
            header += "최근 기사 " + TIME.format(latest) + " · 수집 지연 가능\n";
        }
        return rank(articles, dictionary, rising ? split : null, header);
    }

    private static String rank(List<TrendHeadlines.Entry> articles, TrendDictionary dictionary,
                               LocalDateTime split, String header) {
        boolean rising = split != null;
        var current = new HashMap<String, Topic>();
        var previous = new HashMap<String, Integer>();
        int baseline = 0;
        int recent = 0;
        NewsKeywords.Report report;
        try (var keywords = new NewsKeywords(dictionary)) {
            report = keywords.analyzeAll(articles.stream().map(TrendHeadlines.Entry::normalized).toList());
        }
        for (int i = 0; i < articles.size(); i++) {
            var article = articles.get(i);
            var row = article.source();
            var words = report.words().get(i);
            if (words.isEmpty()) continue;
            if (rising && row.published().isBefore(split)) {
                baseline++;
                words.forEach(word -> previous.merge(word, 1, Integer::sum));
                continue;
            }
            recent++;
            String host = NewsLink.publisher(row.link(), row.company());
            for (String word : words) {
                var topic = current.computeIfAbsent(word, w -> new Topic(w, article));
                topic.titles.add(article.normalized());
                if (!host.isBlank()) topic.hosts.add(host);
            }
        }
        if (rising && previous.isEmpty()) return header + "직전 3시간의 비교 자료가 부족합니다.";
        if (rising && (baseline < 3 || recent < 3)) {
            if (current.isEmpty()) return header + "집계 기준을 충족하는 키워드가 없습니다.";
            header += "표본 부족 가능 · 직전 " + baseline + "건 / 최근 " + recent + "건\n";
        }
        var selected = selectTopics(current.values(), previous, rising, report.vocabulary());
        if (selected.isEmpty()) return header + "집계 기준을 충족하는 키워드가 없습니다.";
        StringBuilder out = new StringBuilder(header);
        int rank = 0;
        for (Topic t : selected) {
            out.append(++rank).append(". **").append(t.word).append("** ");
            if (rising) out.append(previous.getOrDefault(t.word, 0)).append(" → ");
            var source = t.latest.source();
            out.append(t.count()).append("건 · ")
                    .append(NewsLink.format(source.published(), t.latest.title(), source.link())).append("\n");
        }
        return out.append("수집 기사 제목 기준 · 중복 제목 및 링크 제외").toString();
    }

    private static List<Topic> selectTopics(Collection<Topic> current, Map<String, Integer> previous,
                                            boolean rising, TrendVocabulary vocabulary) {
        var ranked = current.stream()
                .filter(t -> t.count() >= (rising ? 3 : 2) && t.count() > previous.getOrDefault(t.word, 0))
                .sorted(Comparator.<Topic>comparingInt(t -> t.count() - previous.getOrDefault(t.word, 0)).reversed()
                        .thenComparing(Comparator.comparingInt((Topic t) -> t.hosts.size()).reversed())
                        // When coverage ties, show the full compound before its shorter parts.
                        .thenComparing(Comparator.comparingInt((Topic t) -> t.word.length()).reversed())
                        .thenComparing(t -> t.word)).toList();
        // A shared noun such as 금리 must not hide both 금리인상 and 금리인하.
        // Only compounds that passed this report's threshold can explain a broader term.
        Map<String, Set<String>> covered = new HashMap<>();
        for (Topic t : ranked) {
            for (String part : vocabulary.components(t.word)) {
                covered.computeIfAbsent(part, ignored -> new HashSet<>()).addAll(t.titles);
            }
        }
        var selected = new ArrayList<Topic>();
        for (Topic t : ranked) {
            if (covered.containsKey(t.word) && t.overlaps(covered.get(t.word))) continue;
            var parts = vocabulary.components(t.word);
            // A frequent subject (e.g. 한국은행) can cover several distinct decisions.
            // Suppress a compound only if its coverage also explains the other topic.
            if (selected.stream().anyMatch(other -> !parts.contains(other.word)
                    && t.overlaps(other.titles) && (parts.isEmpty() || other.overlaps(t.titles)))) continue;
            selected.add(t);
            if (selected.size() == 10) break;
        }
        return selected;
    }

    private static class Topic {
        final String word;
        final TrendHeadlines.Entry latest;
        final Set<String> titles = new HashSet<>();
        final Set<String> hosts = new HashSet<>();

        Topic(String word, TrendHeadlines.Entry latest) {
            this.word = word;
            this.latest = latest;
        }

        int count() {
            return titles.size();
        }

        boolean overlaps(Set<String> other) {
            return titles.stream().filter(other::contains).count() >= count() * 0.8;
        }
    }
}
