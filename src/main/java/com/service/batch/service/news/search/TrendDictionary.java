package com.service.batch.service.news.search;

import org.apache.lucene.analysis.ko.dict.UserDictionary;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** One vocabulary for title identity, Nori analysis and ranking in both time windows. */
final class TrendDictionary {
    private static final Pattern SPACES = Pattern.compile("[\\s\\p{Zs}]+");
    // A bracket can also contain the subject. Remove only recognized editorial labels.
    private static final String LABEL = "(?:속보|단독|종합[0-9]*보?|[0-9]+보|포토|영상|특징주|게시판|부고|인사|사설|칼럼"
            + "|오전시황|오후시황|마감시황|개장시황|마켓라이브|종목[+]|분석[+])";
    // RSS ingestion removes square brackets. Bare labels must still be unambiguous.
    private static final String BARE_LABEL = "(?:속보|특징주|게시판|마켓라이브|오전시황|오후시황|마감시황|개장시황)";
    private static final Pattern EDITORIAL = Pattern.compile(
            "^(?:(?:[〈【\\[] *" + LABEL + " *[〉】\\]]|" + BARE_LABEL + "(?= |[:·|]|$)) *[:·|]? *)+"
                    + "|(?: *[〈【\\[] *" + LABEL + " *[〉】\\]]| *[(](?:종합[0-9]*보?|[0-9]+보)[)])+$");
    private static final Pattern UNIT_SPACE = Pattern.compile("(?<=[0-9]) +(?=(?:[KMGT]HZ|[KMGT]B|[KMGT]W(?:H)?)(?![A-Z0-9]))");
    private static final String PARTICLE = "(?:뿐만|에서는|에서도|으로부터|로부터|으로는|으로도|에선|에서|으로|까지|부터|에게"
            + "|에는|에도|보다|처럼|마저|조차|까지도|부터는|은|는|이|가|을|를|의|에|와|과|로|도|만)?";
    private static final Set<String> INDICES = Set.of("코스피", "코스피200", "코스닥", "나스닥", "나스닥100", "S&P500");
    private final Map<String, String> aliases = new HashMap<>();
    private final Map<String, Set<String>> parts = new HashMap<>();
    private final Pattern variants;
    final UserDictionary nori;
    final Set<String> stopwords;

    TrendDictionary() {
        this(lines("trend-userdict.txt"), lines("trend-aliases.txt"), lines("trend-stopwords.txt"));
    }

    TrendDictionary(List<String> entries, List<String> spellings, List<String> excluded) {
        try {
            stopwords = Set.copyOf(excluded);
            var namesSeen = new HashSet<String>();
            for (String entry : entries) {
                String[] words = SPACES.split(entry);
                if (!namesSeen.add(words[0]) || stopwords.contains(words[0])) {
                    throw new IllegalArgumentException("Repeated or excluded dictionary term: " + words[0]);
                }
                if (words.length == 1) continue;
                var components = Arrays.copyOfRange(words, 1, words.length);
                if (!String.join("", components).equals(words[0])) {
                    throw new IllegalArgumentException("Invalid compound: " + entry);
                }
                parts.put(words[0], Set.copyOf(Arrays.asList(components)));
                addAlias(String.join(" ", components), words[0]);
            }
            for (String row : spellings) {
                String[] names = row.split("\\|", -1);
                if (names.length < 2 || Arrays.stream(names).anyMatch(String::isBlank)) {
                    throw new IllegalArgumentException("Invalid news alias: " + row);
                }
                for (int i = 1; i < names.length; i++) addAlias(names[i].strip(), names[0].strip());
            }
            for (String canonical : aliases.values()) {
                if (aliases.containsKey(canonical) || stopwords.contains(canonical)) {
                    throw new IllegalArgumentException("Chained or excluded news alias: " + canonical);
                }
            }
            for (String variant : aliases.keySet()) {
                if (namesSeen.contains(variant)) {
                    throw new IllegalArgumentException("Alias overrides dictionary term: " + variant);
                }
            }
            variants = variantPattern();
            nori = UserDictionary.open(new StringReader(String.join("\n", entries)));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot load news trend dictionaries", e);
        }
    }

    private Pattern variantPattern() {
        if (aliases.isEmpty()) return Pattern.compile("(?!)");
        // Longest valid form wins. 한은 must not match inside 북한은 or 한은법.
        String choices = aliases.keySet().stream().sorted(Comparator.comparingInt(String::length).reversed())
                .map(form -> Pattern.quote(form) + "(?=" + suffix(aliases.get(form)) + PARTICLE + "(?![가-힣A-Z0-9]))")
                .collect(Collectors.joining("|"));
        return Pattern.compile("(?<![가-힣A-Z0-9])(?:" + choices + ")");
    }

    private String suffix(String canonical) {
        if (INDICES.contains(canonical)) return "(?:지수)?";
        if (parts.containsKey(canonical)) return "(?:폭|세|해야|한다|했다|할|하는)?";
        return "";
    }

    private static List<String> lines(String name) {
        try {
            return new ClassPathResource("news/" + name).getContentAsString(StandardCharsets.UTF_8)
                    .lines().map(String::strip).filter(s -> !s.isEmpty() && !s.startsWith("#"))
                    .map(s -> SPACES.matcher(s.toUpperCase(Locale.ROOT)).replaceAll(" ")).toList();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + name, e);
        }
    }

    private void addAlias(String variant, String canonical) {
        String previous = aliases.putIfAbsent(variant, canonical);
        if (previous != null && !previous.equals(canonical)) {
            throw new IllegalArgumentException("Conflicting news alias: " + variant);
        }
    }

    static String cleanTitle(String title) {
        return EDITORIAL.matcher(SPACES.matcher(title).replaceAll(" ").strip()).replaceAll("").strip();
    }

    String normalize(String title) {
        String text = Normalizer.normalize(title, Normalizer.Form.NFKC).toUpperCase(Locale.ROOT)
                .replace('‐', '-').replace('–', '-');
        text = UNIT_SPACE.matcher(text).replaceAll("");
        return variants.matcher(text).replaceAll(m -> Matcher.quoteReplacement(aliases.get(m.group())));
    }

    Set<String> components(String word) {
        return parts.getOrDefault(word, Set.of());
    }
}
