package com.service.batch.service.news.search;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Report-local vocabulary. Both windows supply evidence before either window is counted. */
final class TrendVocabulary {
    record Noun(int start, int end) {}
    record Unit(String surface, boolean followsSpace) {}
    record Analysis(Set<String> words, List<Unit> units) {}

    private final TrendDictionary dictionary;
    private final Set<String> compact = new HashSet<>();
    private final Map<String, Set<String>> compounds = new HashMap<>();

    TrendVocabulary(TrendDictionary dictionary) {
        this.dictionary = dictionary;
    }

    // MIXED emits a parent followed by nested parts. Work with the union of their
    // offsets, not a concatenation of tokens, so overlapping text is never repeated.
    Analysis observe(String text, Set<String> words, List<Noun> nouns) {
        var units = new ArrayList<Unit>();
        int previousEnd = -1;
        for (int i = 0; i < nouns.size();) {
            int first = i;
            var noun = nouns.get(i++);
            int start = noun.start();
            int end = noun.end();
            while (i < nouns.size() && nouns.get(i).start() <= end) {
                end = Math.max(end, nouns.get(i++).end());
            }
            if (end - start > NewsKeywords.MAX_LENGTH) continue;
            boolean spaced = previousEnd >= 0 && start == previousEnd + 1 && text.charAt(previousEnd) == ' ';
            String surface = text.substring(start, end);
            units.add(new Unit(surface, spaced));
            previousEnd = end;
            observeCompact(text, surface, nouns.subList(first, i));
            // The last constituent of one compound can start another one.
            // For example, 기준금리 + 인하 also contains 금리인하.
            if (spaced) {
                var last = nouns.get(first - 1);
                addRegistered(words, text.substring(last.start(), last.end()) + surface);
            }
            if (i - first > 1) {
                var last = nouns.get(i - 1);
                var before = nouns.get(i - 2);
                if (before.end() == last.start()) addRegistered(words, text.substring(before.start(), last.end()));
            }
        }
        return new Analysis(words, units);
    }

    private void addRegistered(Set<String> words, String compound) {
        if (!dictionary.components(compound).isEmpty()) words.add(compound);
    }

    private void observeCompact(String text, String surface, List<Noun> nouns) {
        if (surface.length() < 3 || !NewsKeywords.TERM.matcher(surface).matches()
                || dictionary.stopwords.contains(surface) || !dictionary.components(surface).isEmpty()) return;
        if (nouns.size() == 1) {
            compact.add(surface);
            return;
        }
        // A trailing single syllable can be a particle mistagged as a noun.
        if (nouns.size() == 2 && nouns.getLast().end() - nouns.getLast().start() == 1) return;
        var parts = new HashSet<String>();
        for (var noun : nouns) {
            var part = text.substring(noun.start(), noun.end());
            if (part.equals(surface)) continue;
            if (dictionary.stopwords.contains(part) || !dictionary.components(part).isEmpty()) return;
            if (part.length() >= 2) parts.add(part);
        }
        compact.add(surface);
        if (!parts.isEmpty()) compounds.computeIfAbsent(surface, ignored -> new HashSet<>()).addAll(parts);
    }

    // Finish the vocabulary before assigning parts. When a spelling changes between
    // windows, its separate tokens must not appear as new subjects in just one window.
    void resolveAll(List<Analysis> analyses) {
        for (var analysis : analyses) matchSpelling(analysis);
        var seen = new HashSet<String>();
        var repeated = new HashSet<String>();
        for (var analysis : analyses) {
            for (var unit : analysis.units()) {
                if (compounds.containsKey(unit.surface())) analysis.words().add(unit.surface());
            }
            // Each set represents one distinct article, even when a term repeats within it.
            for (String word : analysis.words()) {
                if (compounds.containsKey(word) && !seen.add(word)) repeated.add(word);
            }
        }
        compounds.keySet().retainAll(repeated);
        for (var analysis : analyses) {
            var parts = new HashSet<String>();
            for (var word : analysis.words()) parts.addAll(compounds.getOrDefault(word, Set.of()));
            analysis.words().addAll(parts);
        }
        compact.clear();
    }

    // Only match spaces when a continuous noun span attests the same spelling.
    private void matchSpelling(Analysis analysis) {
        var units = analysis.units();
        for (int i = 0; i < units.size(); i++) {
            String form = units.get(i).surface();
            if (dictionary.stopwords.contains(form)) continue;
            for (int j = i + 1; j < units.size() && units.get(j).followsSpace(); j++) {
                String next = units.get(j).surface();
                if (next.length() < 2 || dictionary.stopwords.contains(next)) break;
                form += next;
                if (form.length() > NewsKeywords.MAX_LENGTH) break;
                if (!compact.contains(form)) continue;
                analysis.words().add(form);
                var parts = compounds.computeIfAbsent(form, ignored -> new HashSet<>());
                for (int k = i; k <= j; k++) {
                    String part = units.get(k).surface();
                    if (part.length() >= 2) parts.add(part);
                }
            }
        }
    }

    Set<String> components(String word) {
        return compounds.getOrDefault(word, dictionary.components(word));
    }
}
