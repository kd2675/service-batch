package com.service.batch.hotdeal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class HotdealKeywordsTest {
    private static Deal item(String title) {
        return new Deal("SHEET", "sample", "PPOMPPU", title, "https://example.invalid/sample",
                "KRW", null, null, "판매상점", "디지털기기", LocalDateTime.of(2026, 12, 29, 11, 0), false);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "아이패드 | 애플 아이페드 11세대 | TYPO",
            "아이페드 | 애플 아이패드 11세대 | TYPO",
            "에어팟 | [쿠팡] 에어파 프로 | TYPO",
            "갤럭시,S25 | 겔럭시 S25 자급제 | TYPO",
            "갤럭시 S25 | 겔럭시S25 자급제 | TYPO",
            "뽐뿌,아이패드,256GB | 아이페드 256 GB | TYPO",
            "핫딜시트,아이패드 | 아이페드 할인 | TYPO",
            "logitech | logtech mouse | TYPO",
            "logitech | LoGiTehc mouse | TYPO",
            "logitech | logiteck mouse | TYPO",
            "logitech | logiitech mouse | TYPO",
            "logitech | Logtech 20% 할인 | TYPO",
            "노트북 | [특가] 노트붘 15인치 | TYPO",
            "로지텍 | Logitech MX Master | ALIAS",
            "Logitech | 로지텍 무선마우스 | ALIAS",
            "애플 | [APPLE] iPad Air | ALIAS",
            "아이폰 17 | Apple iPhone17 | ALIAS",
            "에어팟프로 | 에어팟 프로 2세대 | SPACING",
            "에어팟 프로 | 에어팟프로 2세대 | SPACING",
            "SSD,1TB | SSD 1 TB | SPACING",
            "RTX5070 | 그래픽카드 RTX 5070 | SPACING",
            "RTX 5070 Ti | 그래픽카드 RTX5070Ti | SPACING",
            "갤럭시,S25+ | 겔럭시 S25+ 자급제 | TYPO",
            "1TB | 11TB 또는 1TB | EXACT",
            "1.5L | 탄산수 1.5 L 묶음 | SPACING",
            "RTX 5070 | 그래픽카드 ＲＴＸ５０７０ | SPACING",
            "우유 | 멸균우유 1L | EXACT",
            "필터 A1 2개 | 특가 필터 A1 2개 | EXACT",
            "디지털기기,판매상점 | 오늘만 특가 | EXACT",
            "20% | 쿠폰 적용 20% 할인 | EXACT",
            "아이패드 | 아이페드 및 아이패드 | EXACT"
    })
    void acceptsOnlyTheExpectedMatch(String keyword, String title, HotdealKeywords.Match expected) {
        var terms = HotdealQuery.storedKeywords(keyword);
        var offer = item(title);
        assertThat(new HotdealKeywords(terms).match(new HotdealKeywords.Candidate(offer))).isEqualTo(expected);
        assertThat(HotdealQuery.matches(offer, terms)).isTrue();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "갤럭시,S25 | 갤럭시 S24 자급제",
            "갤럭시,S25 | 갤럭시 S250 자급제",
            "갤럭시,S25 | 갤럭시 S25U 자급제",
            "갤럭시,S25 | 갤럭시 S25+ 자급제",
            "갤럭시,S25 | 갤럭시 S25 울트라",
            "아이폰17 | 아이폰 17 Pro",
            "아이폰17프로 | 아이폰 17 프로 맥스",
            "RTX5070 | 그래픽카드 RTX 5080",
            "RTX5070 | 그래픽카드 RTX 5070Ti",
            "RTX5070 | 그래픽카드 RTX 5070 Ti",
            "RTX5070 | 그래픽카드 RTX 50700",
            "ABCDX500 | ABCDY500",
            "ABCDX | ABCDY500",
            "ABCDX 500 | ABCDY 500",
            "SSD,1TB | SSD 2TB 할인",
            "SSD,1TB | SSD 11TB",
            "SSD,1 TB | SSD 1.1 TB",
            "1TB | 1TBps",
            "500ml | 생수 1,500ml",
            "2개 | 필터 12개",
            "필터 A1 2개 | 필터 A 12개",
            "갤럭시,S25,256GB | 겔럭시 S25 128GB",
            "루리웹,아이패드 | [루리웹] 아이페드 할인",
            "우주딜,아이패드 | [우주딜] 아이패드 할인",
            "판매상 | 특가 상품명 오타",
            "버즈 | 버스 이용권",
            "SSD | SD 카드",
            "ipad | ipod",
            "애플 | pineapple juice",
            "로지텍 | logiteck",
            "아이패드 | 아이포드 2세대",
            "logitech | logitack",
            "무선마우스 | 유선마우스",
            "20% | 2000원",
            "a_c | abc",
            "(.*) | 임의의 데이터"
    })
    void rejectsOtherOffersAndKeepsFiltersLiteral(String keyword, String title) {
        assertThat(HotdealQuery.matches(item(title), HotdealQuery.storedKeywords(keyword))).isFalse();
    }

    @Test
    void malformedRulesAndShortWordsCannotTriggerFuzzyAlerts() {
        for (String rule : new String[]{"", ",", "아이패드,,SSD", null, "x".repeat(256), "디지탈기기", "판메상점"}) {
            assertThat(HotdealQuery.matches(item("아이패드 SSD"), HotdealQuery.storedKeywords(rule))).isFalse();
        }
    }
}
