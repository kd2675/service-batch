package com.service.batch.service.news.search;

import org.apache.lucene.analysis.ko.KoreanAnalyzer;
import org.apache.lucene.analysis.ko.KoreanTokenizer;
import org.apache.lucene.analysis.ko.POS;
import org.apache.lucene.analysis.ko.tokenattributes.PartOfSpeechAttribute;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.analysis.tokenattributes.OffsetAttribute;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** One reusable Nori token stream per trend report, including both comparison windows. */
final class NewsKeywords implements AutoCloseable {
    private static final Set<POS.Tag> KEYWORD_TAGS = Set.of(POS.Tag.NNG, POS.Tag.NNP, POS.Tag.SL, POS.Tag.SH);
    static final int MAX_LENGTH = 24;
    static final Pattern TERM = Pattern.compile("[가-힣A-Z0-9]{2," + MAX_LENGTH + "}");
    // Protect only the financial use. In 화재 신고가 접수됐다 the final 가 is a particle.
    private static final Pattern HIGH = Pattern.compile(
            "(?<=52주|52주 |장중 |연중 |사상 |역대 |주가 |종가 |증시 )신고가"
                    + "|(?<=아파트 |부동산 )신고가(?= [0-9]+건)"
                    + "|신고가(?=를|로|에|는|$|[ .·,]*(?:또 |다시 )?"
                    + "(?:경신|갱신|돌파|기록|달성|찍었|찍고|행진|거래|랠리|썼다))");
    private static final String NUMBER = "(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:[.][0-9]+)*";
    private static final Pattern CODE = Pattern.compile(
            "(?<![A-Z0-9])(?:S&P500|[A-Z]+-?[0-9]+(?:[.][0-9]+)*[A-Z0-9]*(?:-[A-Z0-9]+)*"
                    + "|" + NUMBER + "(?:[A-Z][A-Z0-9]*|차전지|세대|분기|차산업|호선|차원))(?![A-Z0-9])");

    private final TrendDictionary dictionary;
    private final KoreanAnalyzer analyzer;
    record Report(List<Set<String>> words, TrendVocabulary vocabulary) {}

    NewsKeywords(TrendDictionary dictionary) {
        this.dictionary = dictionary;
        analyzer = new KoreanAnalyzer(dictionary.nori, KoreanTokenizer.DecompoundMode.MIXED, Set.of(), false);
    }

    Set<String> extract(String title) {
        return analyzeAll(List.of(dictionary.normalize(TrendDictionary.cleanTitle(title)))).words().getFirst();
    }

    Report analyzeAll(List<String> normalizedTitles) {
        var vocabulary = new TrendVocabulary(dictionary);
        var analyses = normalizedTitles.stream().map(title -> analyze(title, vocabulary)).toList();
        vocabulary.resolveAll(analyses);
        return new Report(analyses.stream().map(TrendVocabulary.Analysis::words).toList(), vocabulary);
    }

    private TrendVocabulary.Analysis analyze(String title, TrendVocabulary vocabulary) {
        var nouns = new ArrayList<TrendVocabulary.Noun>();
        Set<String> words = new HashSet<>();
        String text = HIGH.matcher(title).replaceAll(match -> {
            words.add("신고가");
            return "|";
        });
        text = CODE.matcher(text).replaceAll(match -> {
            String code = match.group().replace(",", "");
            if (code.length() <= MAX_LENGTH) words.add(code);
            return "|";
        });
        try (var stream = analyzer.tokenStream("title", text)) {
            var term = stream.addAttribute(CharTermAttribute.class);
            var pos = stream.addAttribute(PartOfSpeechAttribute.class);
            var offset = stream.addAttribute(OffsetAttribute.class);
            stream.reset();
            while (stream.incrementToken()) {
                if (!KEYWORD_TAGS.contains(pos.getLeftPOS())) continue;
                nouns.add(new TrendVocabulary.Noun(offset.startOffset(), offset.endOffset()));
                String word = term.toString().toUpperCase(Locale.ROOT);
                if (TERM.matcher(word).matches()) words.add(word);
            }
            stream.end();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot analyze news headline", e);
        }
        words.removeAll(dictionary.stopwords);
        return vocabulary.observe(text, words, nouns);
    }

    @Override
    public void close() {
        analyzer.close();
    }
}
