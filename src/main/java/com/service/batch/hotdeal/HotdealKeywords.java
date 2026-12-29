package com.service.batch.hotdeal;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Private subscriptions only. Never use approximate matching to discard a deal. */
final class HotdealKeywords {
    // Preserve punctuation and the entire number. Removing all spaces would turn A1 2개 into A12개.
    private static final Pattern PART = Pattern.compile("[가-힣]+|[a-z]+|[0-9]+(?:,[0-9]{3})*(?:\\.[0-9]+)*|[^ ]");
    private static final Pattern SPACES = Pattern.compile("(?U)\\s+");
    private static final Map<String, String> NAMES = Map.ofEntries(
            Map.entry("로지텍", "logitech"), Map.entry("애플", "apple"), Map.entry("삼성", "samsung"),
            Map.entry("갤럭시", "galaxy"), Map.entry("아이패드", "ipad"), Map.entry("아이폰", "iphone"),
            Map.entry("아이팟", "ipod"), Map.entry("아이포드", "ipod"),
            Map.entry("맥북", "macbook"), Map.entry("에어팟", "airpods"), Map.entry("소니", "sony"),
            Map.entry("닌텐도", "nintendo"), Map.entry("플레이스테이션", "playstation"),
            Map.entry("샤오미", "xiaomi"), Map.entry("다이슨", "dyson"), Map.entry("엔비디아", "nvidia"));
    private static final Set<String> MODEL_SUFFIXES = Set.of("ti", "super", "xt", "xtx", "fe", "pro", "max",
            "ultra", "plus", "mini", "lite", "슈퍼", "프로", "맥스", "프로맥스", "울트라", "플러스", "미니", "라이트");

    // Prefer the most literal matching subscription when a recipient has overlapping rules.
    enum Match {
        EXACT(""), SPACING("띄어쓰기"), ALIAS("별칭"), TYPO("유사 철자"), NONE("");

        final String label;
        Match(String label) { this.label = label; }

        String describe(String keyword) {
            return label.isEmpty() ? keyword : keyword + " · " + label;
        }
    }

    private record Part(String value, int start, int end, String spelling) {
        static Part of(String value, int start, int end) {
            char first = value.charAt(0);
            String spelling = null;
            if (first >= '가' && first <= '힣' && value.length() >= 3) {
                spelling = Normalizer.normalize(value, Normalizer.Form.NFD);
            } else if (latin(first) && value.length() >= 4) {
                spelling = value;
            }
            return new Part(value, start, end, spelling);
        }

        boolean number() { return Character.isDigit(value.charAt(0)); }
        boolean english() { return latin(value.charAt(0)); }
        String name() { return NAMES.getOrDefault(value, value); }

        boolean similar(Part other) {
            if (spelling == null || other.spelling == null || english() != other.english()) return false;
            if (english() && value.length() < 5) return false;
            // Known, distinct names can be a single vowel apart (아이패드 and 아이포드).
            if (NAMES.containsKey(value) && NAMES.containsKey(other.value)) return false;
            return oneEdit(spelling, other.spelling);
        }

        private static boolean latin(char ch) { return ch >= 'a' && ch <= 'z'; }
    }

    private record Text(String value, String compact, List<Part> parts, boolean numeric) {
        static Text of(String input) {
            String value = SPACES.matcher(Normalizer.normalize(input, Normalizer.Form.NFKC))
                    .replaceAll(" ").strip().toLowerCase(Locale.ROOT);
            var parts = PART.matcher(value).results()
                    .map(m -> Part.of(m.group(), m.start(), m.end())).toList();
            return new Text(value, value.replace(" ", ""), parts, parts.stream().anyMatch(Part::number));
        }

        boolean codeLetters(int index, boolean allowSpace) {
            Part part = parts.get(index);
            if (!part.english()) return false;
            Part left = index > 0 ? parts.get(index - 1) : null;
            Part right = index + 1 < parts.size() ? parts.get(index + 1) : null;
            return left != null && left.number() && (allowSpace || left.end == part.start)
                    || right != null && right.number() && (allowSpace || right.start == part.end);
        }

        boolean modelSuffixAfter(int last) {
            if (last + 1 == parts.size()) return false;
            Part part = parts.get(last);
            Part next = parts.get(last + 1);
            if (!part.number() && !MODEL_SUFFIXES.contains(part.value)) return false;
            return MODEL_SUFFIXES.contains(next.value) || next.value.equals("+") && part.end == next.start;
        }
    }

    static final class Candidate {
        private final Deal deal;
        private final Text title;

        Candidate(Deal deal) {
            this.deal = deal;
            title = Text.of(deal.title());
        }
    }

    private record Term(String provider, String source, Text query) {
        Term(String term) {
            this(HotdealQuery.provider(term), HotdealQuery.source(term), Text.of(term));
        }

        Match match(Candidate item) {
            if (!provider.isEmpty()) return provider.equals(item.deal.provider()) ? Match.EXACT : Match.NONE;
            if (!source.isEmpty()) return source.equals(item.deal.source()) ? Match.EXACT : Match.NONE;
            if (query.value.isEmpty()) return Match.NONE;
            if (item.deal.merchant().equalsIgnoreCase(query.value)
                    || item.deal.category().equalsIgnoreCase(query.value)) return Match.EXACT;
            Text title = item.title;
            if (!query.numeric) {
                if (title.value.contains(query.value)) return Match.EXACT;
                if (query.compact.length() >= 3 && title.compact.contains(query.compact)) return Match.SPACING;
            }
            Match best = Match.NONE;
            for (int pos = 0; pos + query.parts.size() <= title.parts.size(); pos++) {
                Match hit = at(title, pos);
                if (hit == Match.EXACT) return hit;
                if (hit.compareTo(best) < 0) best = hit;
            }
            return best;
        }

        private Match at(Text title, int pos) {
            int start = title.parts.get(pos).start;
            int last = pos + query.parts.size() - 1;
            int end = title.parts.get(last).end;
            if (query.numeric && (insideCode(title.value, start) || insideCode(title.value, end)
                    || title.modelSuffixAfter(last))) return Match.NONE;
            Match result = Match.EXACT;
            for (int i = 0; i < query.parts.size(); i++) {
                Part wanted = query.parts.get(i);
                Part actual = title.parts.get(pos + i);
                if (wanted.value.equals(actual.value)) continue;
                if (wanted.name().equals(actual.name())) {
                    if (result != Match.TYPO) result = Match.ALIAS;
                    continue;
                }
                // Never edit a number, punctuation, a short word or the letters of a model code.
                if (result == Match.TYPO || !wanted.similar(actual)) return Match.NONE;
                // A number requested with the word is significant even across a space.
                // A separate price or percentage next to a brand in a title is not a code.
                if (query.codeLetters(i, true) || title.codeLetters(pos + i, false)) return Match.NONE;
                result = Match.TYPO;
            }
            if (result == Match.EXACT && !title.value.startsWith(query.value, start)) return Match.SPACING;
            return result;
        }

        // S25 is not S250 or S25U. A Korean word next to the code is a normal title boundary.
        private static boolean insideCode(String value, int offset) {
            if (offset == 0 || offset == value.length()) return false;
            char before = value.charAt(offset - 1);
            char after = value.charAt(offset);
            return Part.latin(before) && Character.isDigit(after) || Character.isDigit(before) && Part.latin(after);
        }
    }

    private final List<Term> terms;

    HotdealKeywords(List<String> terms) {
        this.terms = terms.stream().map(Term::new).toList();
    }

    Match match(Candidate item) {
        if (terms.isEmpty()) return Match.NONE;
        Match result = Match.EXACT;
        for (Term term : terms) {
            Match hit = term.match(item);
            if (hit == Match.NONE) return Match.NONE;
            if (hit.compareTo(result) > 0) result = hit;
        }
        return result;
    }

    // Bounded Damerau-Levenshtein distance of one. Compare Hangul in decomposed jamo.
    private static boolean oneEdit(String a, String b) {
        if (Math.abs(a.length() - b.length()) > 1) return false;
        int i = 0;
        int common = Math.min(a.length(), b.length());
        while (i < common && a.charAt(i) == b.charAt(i)) i++;
        if (i == common) return true;
        if (a.length() != b.length()) {
            return a.regionMatches(i + a.length() - common, b, i + b.length() - common, common - i);
        }
        if (a.regionMatches(i + 1, b, i + 1, common - i - 1)) return true;
        return i + 1 < common && a.charAt(i) == b.charAt(i + 1) && a.charAt(i + 1) == b.charAt(i)
                && a.regionMatches(i + 2, b, i + 2, common - i - 2);
    }
}
