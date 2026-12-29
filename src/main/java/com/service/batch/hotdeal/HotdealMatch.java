package com.service.batch.hotdeal;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** Build once per candidate. A store's product can have several options and offers. */
record HotdealMatch(Deal deal, String post, String merchant, String product) {
    enum Reason { POST, PRODUCT, OFFER }
    private static final Pattern PACK_MULTIPLIER =
            Pattern.compile("(?<=[가-힣]) [x×] (?=[1-9][0-9]{0,3}(?:개|봉|팩|병|캔|매|입|롤|세트)$)");

    static HotdealMatch resolve(Deal deal, Map<String, String> verifiedProducts) {
        String key = deal.postKey();
        if (key != null && deal.productKey() == null) deal = deal.withProduct(verifiedProducts.get(key));
        return new HotdealMatch(deal);
    }

    HotdealMatch(Deal deal) {
        this(deal, deal.postNumber(), deal.comparableMerchant(), deal.productTitle());
    }

    Reason compare(HotdealMatch other) {
        Deal b = other.deal;
        if (deal.provider().equals(b.provider()) && deal.key().equals(b.key())) return Reason.POST;
        if (deal.source().equals(b.source()) && post != null && other.post != null) {
            return post.equals(other.post) ? Reason.POST : null;
        }
        if (deal.link().equals(b.link())) return Reason.POST;
        if (!deal.currency().equals(b.currency()) || deal.price() == null || !deal.price().equals(b.price())
                || !compatibleFreight(deal.shipping(), b.shipping())) return null;
        boolean bothProducts = deal.productKey() != null && b.productKey() != null;
        if (bothProducts && !deal.productKey().equals(b.productKey())) return null;
        if (!merchant.isBlank() && !other.merchant.isBlank() && !merchant.equals(other.merchant)) return null;
        if (product.isBlank() || other.product.isBlank()) return null;
        if (bothProducts) {
            // Only an identical store ID permits this spelling difference. Keep the count and unit.
            String left = PACK_MULTIPLIER.matcher(product).replaceFirst(" ");
            String right = PACK_MULTIPLIER.matcher(other.product).replaceFirst(" ");
            return left.equals(right) ? Reason.PRODUCT : null;
        }
        if (!product.equals(other.product)) return null;
        // Without stable evidence, both sellers and the price must be explicit.
        if (merchant.isBlank() || other.merchant.isBlank() || deal.price().signum() <= 0) return null;
        return Reason.OFFER;
    }

    private static boolean compatibleFreight(BigDecimal a, BigDecimal b) {
        return Objects.equals(a, b) || (a == null && b.signum() == 0) || (b == null && a.signum() == 0);
    }
}
