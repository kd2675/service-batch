package com.service.batch.service.news.search;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class NewsKeywordsTest {
    @Test
    void keepsNounsAndRemovesParticlesVerbsAdverbsAndStopwords() {
        try (var keywords = new NewsKeywords(new TrendDictionary())) {
            assertThat(keywords.extract("삼성전자에서는 반도체가 급등했다"))
                    .containsExactlyInAnyOrder("삼성전자", "반도체", "급등");
            assertThat(keywords.extract("기자가 뉴스를 발표하고 공개했다")).isEmpty();
            assertThat(keywords.extract("아주 빠르게 달렸다")).isEmpty();
            assertThat(keywords.extract("구름이 끼고 비가 내렸다")).containsExactly("구름");
        }
    }

    @Test
    void preservesNamedEntitiesAndDecomposesConfiguredCompounds() {
        try (var keywords = new NewsKeywords(new TrendDictionary())) {
            assertThat(keywords.extract("경기도의 국제유가가 올랐다"))
                    .containsExactlyInAnyOrder("경기도", "국제유가");
            assertThat(keywords.extract("반도체산업과 금리인하를 발표했다"))
                    .containsExactlyInAnyOrder("반도체산업", "반도체", "산업", "금리인하", "금리", "인하");
            assertThat(keywords.extract("기준 금리 인하")).contains("기준금리", "금리인하");
            assertThat(keywords.extract("기준금리인상")).contains("기준금리", "금리인상");
            assertThat(keywords.extract("한국은행에서는 기준금리를 동결했다"))
                    .contains("한국은행", "기준금리", "금리").doesNotContain("기준", "은행", "금리동결");
        }
    }

    @Test
    void keepsProductCodesAndMixedScriptNamesWithoutPartialTokens() {
        try (var keywords = new NewsKeywords(new TrendDictionary())) {
            assertThat(keywords.extract("sk하이닉스에선 HBM4를, 삼성전자에서도 hbm4가"))
                    .containsExactlyInAnyOrder("SK하이닉스", "삼성전자", "HBM4");
            assertThat(keywords.extract("AI가 5G의 3D는 2차전지를 HBM4E와 GPT-5가 주도했다"))
                    .contains("AI", "5G", "3D", "2차전지", "HBM4E", "GPT-5")
                    .doesNotContain("HBM", "GPT", "전지");
            assertThat(keywords.extract("2026년 12월 15일 100억원 50%")).isEmpty();
        }
    }

    @Test
    void resolvesKnownSpellingVariantsWithoutMergingUnrelatedWords() {
        try (var keywords = new NewsKeywords(new TrendDictionary())) {
            assertThat(keywords.extract("SK　하이닉스에서는 국제 유가와 금리  인하를 분석"))
                    .contains("SK하이닉스", "국제유가", "금리인하", "금리", "인하").doesNotContain("SK", "하이닉스");
            assertThat(keywords.extract("한국은행과 한은이 미국 연방준비제도와 연준을 논의"))
                    .contains("한국은행", "연준").doesNotContain("한은", "연방준비제도");
            assertThat(keywords.extract("북한은 한은법 개정에 반대")).doesNotContain("한국은행");
            assertThat(keywords.extract("금리와 인하 가능성")).doesNotContain("금리인하");
            assertThat(keywords.extract("원·달러 원/달러 원달러")).containsExactly("원달러");
        }
    }

    @Test
    void preservesDecimalsGroupedUnitsIndexNamesAndVersionNumbers() {
        try (var keywords = new NewsKeywords(new TrendDictionary())) {
            assertThat(keywords.extract("GPT-4.1과 GPT-4.5, 3.5GHz, 1.5TB, 2.5세대, 1,000MW, S&P 500"))
                    .contains("GPT-4.1", "GPT-4.5", "3.5GHZ", "1.5TB", "2.5세대", "1000MW", "S&P500")
                    .doesNotContain("GPT-4", "5GHZ", "5TB", "5세대", "000MW", "P500");
            assertThat(keywords.extract("Ｓ＆Ｐ５００과 ５Ｇ, HBM4E도")).contains("S&P500", "5G", "HBM4E");
            assertThat(keywords.extract("3.5% 12,500원 2026.12.16")).isEmpty();
        }
    }

    @Test
    void separatesMarketPricesFromIncidentReports() {
        try (var keywords = new NewsKeywords(new TrendDictionary())) {
            assertThat(keywords.extract("삼성전자 신고가")).contains("신고가").doesNotContain("신고");
            assertThat(keywords.extract("52주신고가")).contains("신고가").doesNotContain("신고");
            assertThat(keywords.extract("삼성전자 52주 신고가")).contains("신고가").doesNotContain("신고");
            assertThat(keywords.extract("장중 신고가를 경신했다")).contains("신고가").doesNotContain("고가", "신고");
            assertThat(keywords.extract("52주 신저가와 사상 최고가")).contains("신저가", "최고가");
            assertThat(keywords.extract("화재 신고가 접수됐다")).contains("신고").doesNotContain("신고가");
        }
    }

    @Test
    void excludesLabelsAndEnglishFunctionWordsWithoutDroppingEntities() {
        try (var keywords = new NewsKeywords(new TrendDictionary())) {
            assertThat(keywords.extract("특징주 삼성전자 상승")).contains("삼성전자").doesNotContain("특징주", "특징");
            assertThat(keywords.extract("엔비디아마저 NVIDIA")).containsExactly("엔비디아");
            assertThat(keywords.extract("삼전닉스")).containsExactly("삼전닉스");
            assertThat(keywords.extract("특징을 분석했다")).contains("특징");
            assertThat(keywords.extract("The race to invest in AI and 5G")).contains("AI", "5G")
                    .doesNotContain("THE", "TO", "IN", "AND");
        }
    }

    @Test
    void everyDictionaryEntryAndAliasProducesItsCanonicalKeyword() throws IOException {
        try (var keywords = new NewsKeywords(new TrendDictionary())) {
            for (String file : new String[]{"trend-userdict.txt", "trend-aliases.txt"}) {
                var rows = new ClassPathResource("news/" + file).getContentAsString(StandardCharsets.UTF_8);
                for (String row : rows.lines().map(String::strip).toList()) {
                    if (row.isBlank() || row.startsWith("#")) continue;
                    String[] forms = row.contains("|") ? row.split("\\|") : new String[]{row.split(" ")[0]};
                    for (String form : forms) {
                        assertThat(keywords.extract(form)).as(form).contains(forms[0]);
                    }
                }
            }
        }
    }

    @Test
    void acceptsCommonIndexSuffixesAndTechnicalUnitSpacingWithoutNumericFragments() {
        try (var keywords = new NewsKeywords(new TrendDictionary())) {
            assertThat(keywords.extract("S&P 500지수와 KOSPI 200지수")).contains("S&P500", "코스피200");
            assertThat(keywords.extract("3.5 GHz 및 1,000 MW, GPT‑4.1")).contains("3.5GHZ", "1000MW", "GPT-4.1")
                    .doesNotContain("GHZ", "MW", "GPT", "5GHZ");
            assertThat(keywords.extract("2026 AI 산업 전망")).contains("AI").doesNotContain("2026AI");
        }
    }

    @Test
    void distinguishesProductNamesAndRecognizesCompoundEndings() {
        try (var keywords = new NewsKeywords(new TrendDictionary())) {
            assertThat(keywords.extract("삼성 전자우")).contains("삼성전자우").doesNotContain("삼성전자");
            assertThat(keywords.extract("금리 인하폭 확대")).contains("금리인하");
            assertThat(keywords.extract("금리 인하해야")).contains("금리인하");
            assertThat(keywords.extract("금리 인하대학교")).doesNotContain("금리인하");
            assertThat(keywords.extract("이차전지와 2차전지")).containsExactly("2차전지");
            assertThat(keywords.extract("북한은 한은법 검토")).doesNotContain("한국은행");
        }
    }

    @Test
    void handlesMarketPunctuationAndTitleSuffixLabels() {
        try (var keywords = new NewsKeywords(new TrendDictionary())) {
            assertThat(keywords.extract("LG전자, 신고가…경신")).contains("신고가").doesNotContain("신고");
            assertThat(keywords.extract("삼성전자 신고가 찍었다")).contains("신고가").doesNotContain("신고");
            assertThat(keywords.extract("화재 신고가 이어졌다")).contains("신고").doesNotContain("신고가");
            assertThat(keywords.extract("SK하이닉스 [특징주]")).doesNotContain("특징");
        }
    }

    @Test
    void rejectsAmbiguousOrInvalidDictionaries() {
        var empty = List.<String>of();
        for (var entries : List.of(List.of("금리인하 금리 인상"),
                List.of("금리", "금리"), List.of("뉴스"))) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> new TrendDictionary(entries, empty, List.of("뉴스")));
        }
        for (var aliases : List.of(List.of("금리|"), List.of("금리|이율", "이자|이율"),
                List.of("한국은행|한은", "한은|중앙은행"), List.of("뉴스|기사"),
                List.of("이율|금리"), List.of("이율|이율"))) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> new TrendDictionary(List.of("금리"), aliases, List.of("뉴스")));
        }
    }

    @Test
    void indexSuffixOnlyExtendsIndexNamesAndNotOtherAliases() {
        var dictionary = new TrendDictionary();
        assertThat(dictionary.normalize("한은지수와 KOSPI 200지수")).isEqualTo("한은지수와 코스피200지수");
        assertThat(dictionary.normalize("한은과 NVIDIA의 실적")).isEqualTo("한국은행과 엔비디아의 실적");
    }

    @Test
    void preservesTechnologyAndFinanceNamesFromFeedHeadlines() {
        try (var keywords = new NewsKeywords(new TrendDictionary())) {
            assertThat(keywords.extract("나스닥100 편입 앞둔 앤트로픽"))
                    .contains("나스닥100", "앤트로픽").doesNotContain("앤트", "나스닥");
            assertThat(keywords.extract("NASDAQ-100지수와 Anthropic, OpenAI의 ChatGPT"))
                    .contains("나스닥100", "앤트로픽", "오픈AI", "챗GPT").doesNotContain("NASDAQ-100", "ANTHROPIC");
            assertThat(keywords.extract("카카오 AI에이전트 플랫폼 출시"))
                    .contains("AI", "에이전트").doesNotContain("이전");
            assertThat(keywords.extract("업비트·빗썸 이어 코인원도 가상자산 이전"))
                    .contains("업비트", "빗썸", "코인원", "가상자산", "이전").doesNotContain("비트", "인원");
        }
    }

    @Test
    void marketHighsAndIncidentReportsRemainSeparateInAdditionalContexts() {
        try (var keywords = new NewsKeywords(new TrendDictionary())) {
            for (var title : List.of("삼성전자 신고가 행진", "아파트 신고가 거래", "SK하이닉스, 신고가 또 경신",
                    "삼성전자 신고가 다시 썼다", "부동산 신고가 4건")) {
                assertThat(keywords.extract(title)).as(title).contains("신고가").doesNotContain("신고");
            }
            for (var title : List.of("화재 신고가 잇따라", "폭행 신고가 또 접수됐다", "보이스피싱 신고가 급증")) {
                assertThat(keywords.extract(title)).as(title).contains("신고").doesNotContain("신고가");
            }
        }
    }

    @Test
    void infersCompoundsWithoutConfiguredTermsAndNeverReusesReportEvidence() {
        var empty = List.<String>of();
        try (var keywords = new NewsKeywords(new TrendDictionary(empty, empty, empty))) {
            var reports = List.of("루미 노바 랩스 기술", "루미노바랩스에서 연구", "루미노바랩스가 개발");
            for (var titles : List.of(reports, reports.reversed())) {
                var report = keywords.analyzeAll(titles);
                assertThat(report.words()).allSatisfy(words -> assertThat(words).contains("루미노바랩스"));
                assertThat(report.vocabulary().components("루미노바랩스")).contains("루미", "노바", "랩스");
            }
            var spaced = keywords.analyzeAll(List.of("루미 노바 랩스 생산", "루미 노바 랩스 투자"));
            assertThat(spaced.words()).allSatisfy(words -> assertThat(words).doesNotContain("루미노바랩스"));
            var once = keywords.analyzeAll(List.of("루미노바랩스 루미노바랩스"));
            assertThat(once.vocabulary().components("루미노바랩스")).isEmpty();
        }
    }
}
