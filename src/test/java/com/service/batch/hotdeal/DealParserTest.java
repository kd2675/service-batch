package com.service.batch.hotdeal;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

class DealParserTest {
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 29, 10, 40);

    @Test
    void productKeysOnlyUseDirectStoreIdsAndConflictingCardsNeverGuess() {
        assertThat(UjuCards.productKey("https://item.gmarket.co.kr/Item?goodscode=4919595430&src=abc"))
                .isEqualTo("gmarket:4919595430");
        assertThat(UjuCards.productKey("https://m.brand.naver.com/store/products/13855801090?x=ref"))
                .isEqualTo("naver:13855801090");
        for (var unsafe : List.of("https://naver.me/abc", "https://item.gmarket.co.kr/Item?goodscode=1&goodscode=2",
                "https://www.coupang.com.evil.test/vp/products/1", "https://user@gift.kakao.com/product/10",
                "https://smartstore.naver.com/../shop/products/555")) {
            assertThat(UjuCards.productKey(unsafe)).isNull();
        }
        String card = """
                <article class="deal-card" data-id="9" data-source="아카라이브">
                 <a class="deal-title-link" href="/deal/9"></a>
                 <a class="source" href="https://arca.live/b/hotdeal/123"></a>
                 <a class="btn-buy" href="https://gift.kakao.com/product/%s"></a></article>
                """;
        assertThat(UjuCards.parse(card.formatted("1")).products()).containsEntry("9","kakao:1");
        assertThat(UjuCards.parse(card.formatted("1") + card.formatted("2")).products()).isEmpty();
    }

    @Test
    void sheetUsesOpaqueKeysHandlesIndividualErrorsAndPreservesUnknownAmounts() {
        String json = """
                {"deals":[null,{},{"slug":"테스트-ppomppu-42","sourceSlug":"ppomppu","sourceIsActive":true,
                "title":"물건","currency":"KRW","price":null,"shippingFee":0,"postedAt":1798507790000},
                {"sourceSlug":"toss"},{"sourceSlug":"arcalive","sourceIsActive":false},
                {"slug":"../invalid","sourceSlug":"clien","sourceIsActive":true},
                {"slug":"x","sourceSlug":"eomisae","sourceIsActive":true,"currency":"USD","price":1}],
                "nextCursor":"a+/==&"}
                """;
        var page = DealParser.sheet(json);
        assertThat(page.cursor()).isEqualTo("a+/==&");
        assertThat(page.deals()).singleElement().satisfies(d -> {
            assertThat(d.key()).isEqualTo("테스트-ppomppu-42");
            assertThat(d.link()).startsWith("https://hotdealsheet.com/deal/%");
            assertThat(d.postedAt()).isEqualTo("2026-12-29T10:29:50");
            assertThat(d.price()).isNull();
            assertThat(d.shipping()).isZero();
        });
        assertThatThrownBy(() -> DealParser.sheet("{\"deals\":[]}")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void normalizesEscapedDisplayTextOnceWithoutChangingKeysOrCursors() {
        var page = DealParser.sheet("""
                {"deals":[{"slug":"A&amp;B-ruliweb-42","sourceSlug":"ruliweb","sourceIsActive":true,
                "title":"[A&amp;B] 1 &amp; 2 팩 (&#36;12.50)","merchant":"A&amp;B","category":"C&amp;amp;D",
                "currency":"USD","price":13,"shippingFee":null,"postedAt":1798507790000}],
                "nextCursor":"a&amp;b"}
                """);
        var deal = page.deals().getFirst();
        assertThat(page.cursor()).isEqualTo("a&amp;b");
        assertThat(deal.key()).isEqualTo("A&amp;B-ruliweb-42");
        assertThat(deal.link()).endsWith("A%26amp%3BB-ruliweb-42");
        assertThat(deal.title()).isEqualTo("[A&B] 1 & 2 팩 ($12.50)");
        assertThat(deal.merchant()).isEqualTo("A&B");
        assertThat(deal.category()).isEqualTo("C&amp;D");
        assertThat(deal.price()).isEqualByComparingTo("12.50");
        var original = fromTitle("[A&B] 1 & 2 팩 ($12.50)");
        assertThat(HotdealNotifications.same(deal, original)).isTrue();
    }

    @Test
    void keepsJsonAndRssDisplayTextConsistentForKeywordMatching() throws Exception {
        var json = DealParser.uju("""
                {"latest_deals":[{"id":7,"title":"A&amp;B &#x26; C & D","mall":"A&amp;B",
                "price_krw":1234,"shipping_krw":null,"total_krw":null,
                "url":"https://ujudeal.com/deal/7","observed_at":"2026-12-29T01:40:00Z"}]}
                """).getFirst();
        var feed = DealParser.rss("UJU", rss(json.link(), "A&amp;B &amp; C & D · 1,234원")).getFirst();
        assertThat(json.title()).isEqualTo("A&B & C & D");
        assertThat(json.merchant()).isEqualTo("A&B");
        assertThat(feed.title()).isEqualTo(json.title());
        assertThat(feed.price()).isEqualByComparingTo(json.price());
    }

    @Test
    void ujuRequiresFirstPartyUrlAndConsistentAmounts() {
        var parsed = DealParser.uju("""
                {"latest_deals":[
                {"id":1,"title":"위조","url":"https://attacker.test/deal/1"},
                {"id":2,"title":"오류","price_krw":1,"shipping_krw":2,"total_krw":4,"url":"https://ujudeal.com/deal/2"},
                {"id":3,"title":"상품","price_krw":3200,"shipping_krw":null,"total_krw":null,
                "url":"https://ujudeal.com/deal/3","observed_at":"2026-12-29T01:40:00Z"}]}
                """);
        assertThat(parsed).singleElement().satisfies(d -> {
            assertThat(d.key()).isEqualTo("3");
            assertThat(d.shipping()).isNull();
            assertThat(d.postedAt()).isEqualTo(NOW);
        });
    }

    @Test
    void rssKeepsBoardIdentityAndTitlesOnly() throws Exception {
        var data = rss("https://bbs.ruliweb.com/market/board/1020/read/77?tracking=1",
                "[G마켓] 핫팩 160g 50개 (16,350원/무배)");
        var deal = DealParser.rss("RULIWEB", data).getFirst();
        assertThat(deal.key()).isEqualTo("77");
        assertThat(deal.link()).endsWith("read/77");
        assertThat(deal.price()).isEqualByComparingTo("16350");
        assertThat(deal.shipping()).isZero();
        assertThat(deal.merchant()).isEqualTo("G마켓");
        assertThat(deal.title()).doesNotContain("본문");
        assertThat(DealParser.rss("PPOMPPU", rss("https://www.ppomppu.co.kr/zboard/view.php?id=ppomppu&amp;no=77", "딜")).getFirst().key())
                .isEqualTo("77");
        assertThat(DealParser.rss("EOMISAE", rss("https://eomisae.co.kr/rt/77", "딜")).getFirst().link()).endsWith("/rt/77");
        assertThatThrownBy(() -> DealParser.rss("RULIWEB", rss("https://evil.test/market/board/1020/read/1", "악성"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DealParser.rss("RULIWEB", "<html>login</html>".getBytes())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aggregateRssUsesJsonKeysAndExcludesAffiliates() throws Exception {
        var sheet = DealParser.rss("SHEET", rss("https://hotdealsheet.com/deal/%ED%95%AB-ppomppu-8","제목")).getFirst();
        assertThat(sheet.key()).isEqualTo("핫-ppomppu-8");
        assertThat(sheet.site()).isEqualTo("뽐뿌");
        var uju = DealParser.rss("UJU", rss("https://ujudeal.com/deal/3","상품 · 19,000원(무료배송)")).getFirst();
        assertThat(uju.key()).isEqualTo("3");
        assertThat(uju.price()).isEqualByComparingTo("19000");
        assertThat(uju.title()).isEqualTo("상품");
        assertThatThrownBy(() -> DealParser.rss("SHEET", rss("https://hotdealsheet.com/deal/item-toss-1","광고")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void ppomppuUsesBoardAndPostNumberRegardlessOfQueryOrder() {
        assertThat(DealSource.PPOMPPU.id("/zboard/view.php?no=77&page=4&id=ppomppu")).isEqualTo("77");
        for (String other : List.of("id=other&no=77", "id=ppomppu&no=77&no=1", "id=other&id=ppomppu&no=77", "no=77")) {
            assertThat(DealSource.PPOMPPU.id("/zboard/view.php?" + other)).isNull();
        }
    }

    @Test
    void explicitBoardClosuresReachStorageAndUnrelatedStruckPricesDoNotCloseAnItem() throws Exception {
        String html = """
                <ul>
                <li class="closed"><a href="/economy/1">종료된 행사</a><span data-time="1798507790000"></span></li>
                <li><a href="/economy/2">새로운 행사</a><s>12900원</s><span data-time="1798507790"></span></li>
                </ul>
                """;
        var deals = DealParser.board(DealSource.DAMOANG, html.getBytes(StandardCharsets.UTF_8));
        assertThat(deals).extracting(Deal::expired).containsExactly(true, false);
        assertThat(deals.getFirst().postedAt()).isEqualTo(deals.getLast().postedAt());
    }

    @Test
    void boardOnlyAcceptsCanonicalPostsWithAbsoluteTimes() throws Exception {
        for (DealSource source : List.of(DealSource.CLIEN, DealSource.DAMOANG, DealSource.ARCALIVE, DealSource.QUASARZONE)) {
            String good = source.link("42");
            String html = """
                    <ul><li class="notice"><a href="%s">공지 제목</a><time datetime="2026-12-29T01:40:00Z"></time></li>
                    <li><a href="https://evil.test/">상품 제목</a><time datetime="2026-12-29T01:40:00Z"></time></li>
                    <li><a href="%s">시각 없음</a></li>
                    <li><a href="%s">[몰] 신발 15,000원</a><time datetime="2026-12-29T01:40:00Z"></time></li></ul>
                    """.formatted(source.link("1"), source.link("2"), good);
            assertThat(DealParser.board(source, html.getBytes(StandardCharsets.UTF_8))).singleElement().satisfies(item -> {
                assertThat(item.link()).isEqualTo(good);
                assertThat(item.postedAt()).isEqualTo(NOW);
                assertThat(item.price()).isEqualByComparingTo("15000");
            });
        }
    }

    @Test
    void ambiguousTextNeverBecomesZeroAndShippingIsNotTheProductPrice() {
        for (String title : List.of("네이버페이 5원 적립", "제품 1개 300g", "제품 $12.50 또는 $13", "상품 무료배송",
                "제품 배송비 3000원", "쿠폰 1000원 9000원")) {
            assertThat(fromTitle(title).price()).as(title).isNull();
        }
        assertThat(fromTitle("게임 무료배포").price()).isZero();
        assertThat(fromTitle("제품 20,000원 / 3,000원").shipping()).isEqualByComparingTo("3000");
    }

    @Test
    void distinguishesPaidShippingDatesAndConditionalFreeShipping() {
        Deal keyboard = fromTitle("[몰] 키보드 (29,900/2,500)");
        assertThat(keyboard.price()).isEqualByComparingTo("29900");
        assertThat(keyboard.shipping()).isEqualByComparingTo("2500");
        for (String title : List.of("[게임] 무료 체험 주간 12/29", "무료 체험 2026/12/29", "12/29", "카드 할인 10,000원",
                "제품 (12,000원 / 10,000원)", "제품 (2026/12)")) {
            Deal item = fromTitle(title);
            assertThat(item.price()).as(title).isNull();
            assertThat(item.shipping()).as(title).isNull();
        }
        for (String condition : List.of("5만원 이상 무료배송", "30,000원 이상 무료배송", "조건부 무배", "회원만 무료배송", "2개 구매시 무료배송")) {
            var item = fromTitle("책상 10,000원 (" + condition + ")");
            assertThat(item.price()).isEqualByComparingTo("10000");
            assertThat(item.shipping()).as(condition).isNull();
        }
        assertThat(fromTitle("상품 9,900원 / 무료").shipping()).isZero();
        assertThat(fromTitle("가구 199,000원 배송비 12,000원").shipping()).isEqualByComparingTo("12000");
    }

    @Test
    void shippingAliasesDoNotMergeDifferentQuantitiesConditionsOrKnownOriginalPosts() {
        var a = fromTitle("[몰] 상품 12개 (10,000원/무배)");
        var otherSpelling = Deal.fromTitle("SHEET", "item-ruliweb-1", "RULIWEB", "[몰] 상품 12개 (10000/무료배송)",
                "https://hotdealsheet.com/deal/item-ruliweb-1", "", NOW);
        assertThat(HotdealNotifications.same(a, otherSpelling)).isTrue();
        for (String title : List.of("[몰] 상품 24개 (10,000원/무료배송)", "[몰] 카드 상품 12개 (10,000원/무배)",
                "[몰] 상품 12개 (10,000원/조건부 무료배송)")) {
            var b = Deal.fromTitle("SHEET", "item-ruliweb-7", "RULIWEB", title, "https://hotdealsheet.com/deal/item-ruliweb-7", "", NOW);
            assertThat(HotdealNotifications.same(a, b)).isFalse();
        }
        var first = Deal.fromTitle("RULIWEB", "1", "RULIWEB", a.title(), DealSource.RULIWEB.link("1"), "", NOW);
        var second = Deal.fromTitle("SHEET", "item-ruliweb-2", "RULIWEB", a.title(), DealSource.RULIWEB.link("2"), "", NOW);
        assertThat(HotdealNotifications.same(first, second)).isFalse();
    }

    @Test
    void handlesDollarsAndNeverConvertsOrMixesCurrencies() {
        var usd = fromTitle("제품 $12.50");
        assertThat(usd.currency()).isEqualTo("USD");
        assertThat(usd.price()).isEqualByComparingTo("12.50");
        String json = """
                {"deals":[{"slug":"item-damoang-42","sourceSlug":"damoang","sourceIsActive":true,
                "title":"이어폰 ($109.95 / 미국내 무료배송)","currency":"USD","price":110,"shippingFee":0,"postedAt":1798507790000}]}
                """;
        var item = DealParser.sheet(json).deals().getFirst();
        assertThat(item.price()).isEqualByComparingTo("109.95");
        var other = DealParser.sheet(json.replace("USD","KRW").replace("42","27")).deals().getFirst();
        assertThat(other.price()).isEqualByComparingTo("110");
        assertThat(HotdealNotifications.same(item, other)).isFalse();
    }

    @Test
    void onlyTrustedHttpsProductImagesOnMatchedCardsAreAccepted() {
        String proxy = "/assets/thumb?u=https%3A%2F%2Fcdn4.ppomppu.co.kr%2Fzboard%2Fabc.jpg&c=1&w=700";
        String direct = "https://thumbnail14.coupangcdn.com/thumbnails/remote/512x512ex/image/abc.jpg";
        var images = UjuCards.parse("""
                <a href="/deal/123" class="deal-thumb-link"><img src="%s"></a>
                <a href="/deal/124" class="deal-thumb-link"><img src="%s"></a>
                <a href="/deal/125"><img src="%s"></a>
                <a href="https://example.com/deal/126" class="deal-thumb-link"><img src="%s"></a>
                <a href="/deal/127" class="deal-thumb-link"><img src="/uploads/x.jpg"></a>
                """.formatted(proxy.replace("&", "&amp;"), direct, direct, direct)).thumbnails();
        assertThat(images).hasSize(2).containsEntry("123", "https://ujudeal.com" + proxy).containsEntry("124", direct);
        for (String url : List.of("https://ujudeal.com" + proxy.replace("cdn4.ppomppu.co.kr", "127.0.0.1"),
                direct.replace(".com/", ".com.evil.test/"), direct.replace("https:", "http:"), direct + " | @all",
                direct.replace("abc.jpg", "../x.jpg"), direct.replace("/thumbnails/remote/", "/other/"),
                "https://i1.ruliweb.com/x.svg", "https://user@i1.ruliweb.com/x.jpg", direct + "?key=secret")) {
            assertThat(HotdealThumbnails.checked(url)).as(url).isNull();
        }
    }

    @Test
    void titleLimitIncludesTheEllipsisAndKeepsCompositeEmojiWhole() {
        String title = "가".repeat(34) + "👩‍💻";
        assertThat(HotdealNotifications.shortTitle(title + "나")).isEqualTo(title + "나");
        assertThat(HotdealNotifications.shortTitle(title + "나다")).isEqualTo(title + "…");
    }

    @Test
    void knownPriceSuffixesCanDifferButQuantitiesAndPaymentRulesCannot() {
        var offer = new Deal("SHEET", "water-ppomppu-321", "PPOMPPU", "[네이버] 생수 500ml, 40개 (5,990/무배)",
                "https://hotdealsheet.com/deal/water-ppomppu-321", "KRW", java.math.BigDecimal.valueOf(5990),
                java.math.BigDecimal.ZERO, "네이버", "", NOW, false);
        var other = new Deal("SHEET", "water-eomisae-2", "EOMISAE", "[히든] 생수 500ml 40개 5,990원",
                "https://hotdealsheet.com/deal/water-eomisae-2", "KRW", java.math.BigDecimal.valueOf(5990),
                null, "네이버", "", NOW, false);
        assertThat(HotdealNotifications.same(offer, other)).isTrue();
        for (String variant : List.of("[카드] 생수 500ml 40개 5,990원", "생수 500ml 20개 5,990원", "생수 500ml 40개 7,000원")) {
            var otherTerms = new Deal("UJU", "12", "UJU", variant, "https://ujudeal.com/deal/12",
                    "KRW", other.price(), null, "네이버", "", NOW, false);
            assertThat(HotdealNotifications.same(offer, otherTerms)).isFalse();
        }
    }

    @Test
    void originMustMatchTheCardLabelAndBoardLinkIndependentOfTheImageAndMerchant() {
        String pp = "https://www.ppomppu.co.kr/zboard/view.php?divpage=120&amp;id=ppomppu&amp;no=759502&amp;page=1";
        String arca = "https://arca.live/b/hotdeal/193696652";
        String gold = "https://www.coupang.com/vp/products/8710015911?itemId=3";
        String card = """
                <article class="deal-card" data-id="%1$s" data-source="%2$s" data-mall="네이버">
                <h2><a class="deal-title-link" href="/deal/%1$s">상품</a></h2>
                <a class="source" href="%3$s">원게시글 보기</a></article>
                """;
        var cards = UjuCards.parse(card.formatted("3", "뽐뿌", pp) + card.formatted("7", "아카라이브", arca)
                + card.formatted("2", "쿠팡 골드박스", gold) + card.formatted("9", "뽐뿌", arca)
                + card.formatted("10", "뽐뿌", pp).replace("/deal/10", "/deal/3")
                + card.formatted("11", "아카라이브", arca).replace("class=\"source\"", "class=\"buy\"")
                + card.formatted("12", "뽐뿌", pp) + card.formatted("12", "아카라이브", arca)
                + "<table><tr class='speed-row' data-id='4' data-source='쿠팡 골드박스'></tr></table>");
        assertThat(cards.thumbnails()).isEmpty();
        assertThat(cards.origins()).containsOnlyKeys("3","7","2");
        assertThat(cards.origins().get("3").url()).isEqualTo(DealSource.PPOMPPU.link("759502"));
        var price = DealParser.uju("""
                {"latest_deals":[{"id":2,"title":"[뽐뿌] 샘플","price_krw":100,"shipping_krw":0,"total_krw":100,"mall":"쿠팡",
                  "url":"https://ujudeal.com/deal/2","observed_at":"2026-12-29T01:40:00Z"}]}
                """).getFirst();
        var offer = cards.enrich(price, true, false);
        assertThat(offer.site()).isEqualTo("쿠팡 골드박스");
        assertThat(offer.originUrl()).isEqualTo("https://www.coupang.com/vp/products/8710015911");
        assertThat(offer.purchaseUrl()).isEqualTo(gold);
        assertThat(cards.enrich(price, false, true).purchaseUrl()).isNull();
        assertThat(offer.provider()).isEqualTo("UJU");
        assertThat(offer.link()).isEqualTo(price.link());
        assertThat(offer.hasOriginalLink()).isFalse();
        assertThat(cards.enrich(price, false, true).site()).isEqualTo("미확인");
        assertThat(HotdealQuery.matches(offer, List.of("우주딜","쿠팡 골드박스"))).isTrue();
        assertThat(HotdealQuery.matches(offer, List.of("우주딜","뽐뿌"))).isFalse();
        for (String invalid : List.of("https://arca.live.evil.test/b/hotdeal/123", "http://arca.live/b/hotdeal/123",
                "https://evil@arca.live/b/hotdeal/123", "https://arca.live:8443/b/hotdeal/123",
                "https://arca.live/b/other/123", "https://arca.live/b/hotdeal/../hotdeal/123", "not a URI")) {
            assertThat(UjuOrigin.verified("아카라이브",invalid)).isNull();
        }
        assertThat(UjuOrigin.verified("쿠팡 골드박스","https://link.coupang.com/re/abc")).isNull();
    }

    @Test
    void sameOriginalPostIdAcrossLedgersCanHaveDifferentTitles() {
        var uju = Deal.fromTitle("UJU", "94", "UJU", "가전 할인", "https://ujudeal.com/deal/94", "", NOW)
                .withOrigin(UjuOrigin.verified("뽐뿌",DealSource.PPOMPPU.link("987")));
        var sheet = Deal.fromTitle("SHEET", "상품-ppomppu-987", "PPOMPPU", "기획전",
                "https://hotdealsheet.com/deal/post-ppomppu-987", "", NOW);
        assertThat(HotdealNotifications.same(sheet,uju)).isTrue();
        var direct = Deal.fromTitle("PPOMPPU", "987", "PPOMPPU", "제목 변경", DealSource.PPOMPPU.link("987"), "", NOW);
        assertThat(HotdealNotifications.same(direct,uju)).isTrue();
        var other = Deal.fromTitle("PPOMPPU", "988", "PPOMPPU", "가전 할인", DealSource.PPOMPPU.link("988"), "", NOW);
        assertThat(HotdealNotifications.same(other,uju)).isFalse();
    }

    private Deal fromTitle(String title) {
        return Deal.fromTitle("RULIWEB","1","RULIWEB",title,"https://bbs.ruliweb.com", "", NOW);
    }

    static byte[] rss(String link, String title) {
        return """
                <rss version="2.0"><channel><item><title><![CDATA[%s]]></title><link>%s</link>
                <description>본문</description><pubDate>Tue, 29 Dec 2026 10:36:15 +0900</pubDate></item></channel></rss>
                """.formatted(title,link).getBytes(StandardCharsets.UTF_8);
    }
}
