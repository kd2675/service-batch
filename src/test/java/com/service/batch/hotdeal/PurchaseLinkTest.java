package com.service.batch.hotdeal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class PurchaseLinkTest {
    @ParameterizedTest
    @CsvSource({
            "item.gmarket.co.kr/Item?src=ad&goodscode=4919595430, item.gmarket.co.kr/Item?goodscode=4919595430",
            "m.brand.naver.com/store/products/13855801090?nt_source=ad, m.brand.naver.com/store/products/13855801090",
            "smartstore.naver.com/shop-name/products/123?NaPm=abc, smartstore.naver.com/shop-name/products/123",
            "www.coupang.com/vp/products/90?vendorItemId=33&src=ad&itemId=12, www.coupang.com/vp/products/90?itemId=12&vendorItemId=33",
            "gift.kakao.com/product/47?track=abc, gift.kakao.com/product/47",
            "www.11st.co.kr/products/22?redirect=https://bad.test, www.11st.co.kr/products/22",
            "www.lotteon.com/p/product/LO123?sitmNo=LO123_456&dp_infw_cd=ad, www.lotteon.com/p/product/LO123?sitmNo=LO123_456",
            "product.29cm.co.kr/catalog/123?legacy=true, product.29cm.co.kr/catalog/123"
    })
    void emitsOnlyCanonicalProductAndOptionFields(String input, String expected) {
        String href = PurchaseLink.checked("https://" + input, null);
        assertThat(href).isEqualTo("https://" + expected);
        assertThat(PurchaseLink.checked(href, null)).isEqualTo(href);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://www.coupang.com/vp/products/1", "https://www.coupang.com.evil.test/vp/products/1",
            "https://link.coupang.com/a/abc", "https://naver.me/abc", "https://user@gift.kakao.com/product/10",
            "https://www.11st.co.kr:443/products/2", "https://www.11st.co.kr/products/2#redirect",
            "https://smartstore.naver.com/a/../shop/products/22", "https://smartstore.naver.com/%2e%2e/products/22",
            "https://www.coupang.com/vp/products/1?itemId=2&itemId=1",
            "https://www.coupang.com/vp/products/1?vendorItemId=x", "https://www.coupang.com/vp/products/1?itemId=",
            "https://item.gmarket.co.kr/Item?goodscode=1&goodsCode=2",
            "https://www.lotteon.com/p/product/LO123?sitmNo=LO456_7", "https://www.29cm.co.kr/redirect/1"
    })
    void neverForwardsAmbiguousOrUntrustedUrls(String input) {
        assertThat(PurchaseLink.checked(input, null)).isNull();
    }

    @Test
    void goldBoxRetainsConfirmedOptionsAndRejectsContradictoryButtons() {
        String base = "https://www.coupang.com/vp/products/7";
        String item = base + "?itemId=1";
        String option = item + "&vendorItemId=33";
        assertThat(PurchaseLink.goldBox(item, option + "&source=ad", "coupang:7")).isEqualTo(option);
        assertThat(PurchaseLink.goldBox(option, base, "coupang:7")).isEqualTo(option);
        assertThat(PurchaseLink.goldBox(item, base + "?itemId=2", "coupang:7")).isNull();
        assertThat(PurchaseLink.goldBox(item, base + "0", "coupang:7")).isNull();
    }

    @Test
    void distinctOptionsRemainOneDedupIdentityButCannotSupplyAPurchaseLink() {
        String card = """
                <article class="deal-card" data-id="4" data-source="뽐뿌">
                  <a class="deal-title-link" href="/deal/4"></a>
                  <a class="source" href="https://www.ppomppu.co.kr/zboard/view.php?id=ppomppu&amp;no=42"></a>
                  <a class="btn-buy" href="https://www.coupang.com/vp/products/7?itemId=%s"></a>
                </article>
                """;
        var cards = UjuCards.parse(card.formatted(1) + card.formatted(2));
        assertThat(cards.products()).containsEntry("4", "coupang:7");
        assertThat(cards.purchases()).isEmpty();
        assertThat(UjuCards.parse(card.formatted(2).replace("/deal/4", "/deal/8")).purchases()).isEmpty();
        assertThat(PurchaseLink.checked("https://www.coupang.com/vp/products/7", "coupang:8")).isNull();
    }
}
