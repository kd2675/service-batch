package com.service.batch.hotdeal;

import org.springframework.web.util.UriUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Currency;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

record Deal(String provider, String key, String source, String title, String link,
            String currency, BigDecimal price, BigDecimal shipping, String merchant, String category,
            LocalDateTime postedAt, boolean expired, String thumbnail, String originUrl, String productKey,
            String purchaseUrl) {
    Deal(String provider, String key, String source, String title, String link, String currency,
         BigDecimal price, BigDecimal shipping, String merchant, String category, LocalDateTime postedAt,
         boolean expired, String thumbnail, String originUrl, String productKey) {
        this(provider, key, source, title, link, currency, price, shipping, merchant, category, postedAt, expired,
                thumbnail, originUrl, productKey, null);
    }
    Deal(String provider, String key, String source, String title, String link, String currency,
         BigDecimal price, BigDecimal shipping, String merchant, String category, LocalDateTime postedAt,
         boolean expired, String thumbnail, String originUrl) {
        this(provider, key, source, title, link, currency, price, shipping, merchant, category, postedAt, expired,
                thumbnail, originUrl, null);
    }
    Deal(String provider, String key, String source, String title, String link, String currency,
         BigDecimal price, BigDecimal shipping, String merchant, String category, LocalDateTime postedAt, boolean expired) {
        this(provider, key, source, title, link, currency, price, shipping, merchant, category, postedAt, expired, null, null);
    }
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    static final String SHEET = "SHEET";
    static final String UJU = "UJU";
    private static final Pattern MALL = Pattern.compile("^\\[([^\\[\\]]{1,40})]");
    private static final String AMOUNT = "(?:[0-9]{1,3}(?:,[0-9]{3}){1,3}|[0-9]{1,9})";
    private static final Pattern DOLLARS = Pattern.compile(
            "(?i)(?<![A-Z])(?:US\\$|USD\\s*|\\$)\\s*(" + AMOUNT + "(?:\\.[0-9]{1,2})?)(?![\\d.,])");
    private static final Pattern PRICE = Pattern.compile(
            "(?:^|[\\s(])(" + AMOUNT + ")\\s*(?:원(?=\\s|[)/]|$)|(?=\\s*/(?:무배|무료)))");
    private static final Pattern SHIPPING = Pattern.compile(
            "배송비?\\s*:?\\s*(" + AMOUNT + ")\\s*원?\\s*\\)?$");
    private static final Pattern PRICE_AND_FREIGHT = Pattern.compile(
            "(?:^|[\\s(])(" + AMOUNT + ")\\s*(원?)\\s*/\\s*(" + AMOUNT + ")\\s*(원?)\\s*\\)?$");
    private static final Pattern FREE_SHIP = Pattern.compile(
            "(?:무료\\s*배송|배송비\\s*무료|무배|/\\s*무료)\\s*\\)?$");
    private static final Pattern CONDITIONAL = Pattern.compile(
            "이상|조건부|회원만|회원\\s*전용|구매\\s*시|구매하면|묶음\\s*시|가입\\s*시|와우\\s*회원|멤버십|회원\\s*무료배송");
    private static final Pattern SHIP_THRESHOLD = Pattern.compile(
            "(?:^|[\\s(/])" + AMOUNT + "\\s*(?:만\\s*)?원\\s*이상\\s*(?:구매\\s*시\\s*)?(?:무료\\s*배송|무배)\\s*\\)?$");
    private static final Pattern SHEET_POST = Pattern.compile("-([a-z]+)-([0-9]{1,19})$");
    private static final Pattern LISTED_PRICE = Pattern.compile(
            "(?:\\s+|\\s*\\()(" + AMOUNT + ")(?:원(?:\\s*(?:무료배송|무배))?|원?\\s*/\\s*(?:무료배송|무료|무배))\\)?$");
    private static final Pattern FREE = Pattern.compile("(?:^|[ (])무료(?:\\s*배포)?\\s*\\)?$");
    private static final Pattern CREDIT = Pattern.compile("적립|할인\\s*쿠폰|할인\\s*[0-9]|[0-9]원\\s*(?:할인|쿠폰|캐시백)");
    private static final Pattern SPACE = Pattern.compile("(?U)\\s+");
    private static final Pattern ENDED = Pattern.compile("^(?:[\\[(]\\s*)?(?:종료|품절|마감)");

    Deal {
        thumbnail = HotdealThumbnails.checked(thumbnail);
        purchaseUrl = PurchaseLink.checked(purchaseUrl, productKey);
        title = clean(title);
        merchant = clean(merchant);
        category = clean(category);
        expired = expired || ENDED.matcher(title).find();
        int digits = Currency.getInstance(currency).getDefaultFractionDigits();
        price = money(price, digits);
        shipping = money(shipping, digits);
        if (title.isBlank() || title.length() > 512 || key.isBlank() || key.length() > 512
                || link.length() > 2048 || merchant.length() > 128 || category.length() > 128
                || postedAt == null) {
            throw new IllegalArgumentException("Invalid deal fields");
        }
    }

    private static BigDecimal money(BigDecimal amount, int digits) {
        if (amount == null) return null;
        BigDecimal value = amount.stripTrailingZeros();
        if (value.signum() < 0 || value.scale() > Math.min(4, digits) || value.precision() - (long) value.scale() > 15) {
            throw new IllegalArgumentException("Invalid amount");
        }
        return value;
    }

    static BigDecimal dollars(String title) {
        Matcher usd = DOLLARS.matcher(title);
        if (!usd.find()) return null;
        BigDecimal amount = number(usd);
        return usd.find() ? null : amount;
    }

    static BigDecimal sheetPrice(String title, String currency, BigDecimal amount) {
        if (!"USD".equals(currency) || amount == null || amount.scale() != 0 || title.length() > 512) return amount;
        // The sheet sometimes rounds USD to whole dollars. Retain cents only for an unambiguous match.
        BigDecimal precise = dollars(title);
        return precise != null && precise.setScale(0, RoundingMode.HALF_UP).compareTo(amount) == 0 ? precise : amount;
    }

    private static String clean(String raw) {
        return raw == null ? "" : SPACE.matcher(raw).replaceAll(" ").strip();
    }

    static Deal fromTitle(String provider, String key, String source, String title,
                          String link, String category, LocalDateTime postedAt) {
        if (title.length() > 512) throw new IllegalArgumentException("Invalid title");
        String normalized = Normalizer.normalize(clean(title), Normalizer.Form.NFKC);
        Matcher shop = MALL.matcher(normalized);
        Matcher freight = SHIPPING.matcher(normalized);
        Matcher pair = PRICE_AND_FREIGHT.matcher(normalized);
        BigDecimal shipping = null;
        String product = normalized;
        if (freight.find()) {
            shipping = number(freight);
            product = normalized.substring(0, freight.start());
        } else if (pair.find() && (pair.group(2).equals("원") || pair.group(4).equals("원")
                || pair.group(1).contains(",") || (pair.group(1).length() >= 3 && pair.group(3).length() >= 3
                && normalized.endsWith(")")))) {
            // A bare date such as 12/29 is not a price/shipping pair.
            var fee = new BigDecimal(pair.group(3).replace(",", ""));
            // Two large unlabeled amounts can be two offers. Require an explicit
            // 배송비 label for five-digit freight and preserve the title for the reader.
            if (fee.compareTo(BigDecimal.valueOf(10_000)) < 0) {
                shipping = fee;
                product = normalized.substring(0, pair.end(1)) + "원";
            } else {
                product = normalized.substring(0, pair.start());
            }
        } else if (FREE_SHIP.matcher(normalized).find()) {
            shipping = BigDecimal.ZERO;
        }
        if (CONDITIONAL.matcher(normalized).find()) {
            shipping = null;
            product = SHIP_THRESHOLD.matcher(product).replaceFirst("");
        }
        Matcher price = PRICE.matcher(product);
        BigDecimal amount = null;
        String currency = "KRW";
        if (price.find()) {
            amount = number(price);
            if (price.find() || CREDIT.matcher(product).find()) amount = null;
        } else if (DOLLARS.matcher(product).find()) {
            currency = "USD";
            amount = dollars(product);
            if (shipping != null && shipping.signum() != 0) shipping = null;
        } else if (FREE.matcher(product).find() && !product.contains("배송") && !product.contains("원")) {
            amount = BigDecimal.ZERO;
        }
        return new Deal(provider, key, source, title, link, currency, amount, shipping,
                shop.find() ? shop.group(1) : "", category, postedAt, false);
    }

    private static BigDecimal number(Matcher matcher) {
        return new BigDecimal(matcher.group(1).replace(",", ""));
    }

    String comparableMerchant() {
        String shop = merchant.replace(" ", "").toLowerCase(Locale.ROOT);
        return "지마켓".equals(shop) ? "g마켓" : shop;
    }

    // Preserve boundaries: A1 2개 and A 12개 can be different offers.
    String productTitle() {
        String product = Normalizer.normalize(title, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        Matcher shop = MALL.matcher(product);
        if (shop.find() && !merchant.isBlank()) {
            String label = shop.group(1).replace(" ", "");
            if (label.equals(comparableMerchant()) || label.equals("지마켓") && comparableMerchant().equals("g마켓")
                    || label.equals("카카오톡딜") && comparableMerchant().equals("카카오")
                    || label.equals("히든")) product = product.substring(shop.end()).strip();
        }
        Matcher offer = LISTED_PRICE.matcher(product);
        if (price != null && "KRW".equals(currency) && offer.find() && price.compareTo(number(offer)) == 0) {
            product = product.substring(0, offer.start());
        }
        return SPACE.matcher(product.replace(", ", " ")).replaceAll(" ").strip();
    }

    // A slug can identify a post but must never overwrite an actual original URL.
    String postNumber() {
        String original = boardId();
        if (original != null || !SHEET.equals(provider)) return original;
        Matcher suffix = SHEET_POST.matcher(key);
        return suffix.find() && source.equalsIgnoreCase(suffix.group(1)) ? suffix.group(2) : null;
    }

    String postKey() {
        String number = postNumber();
        return number == null ? null : source + ":" + number;
    }

    String boardId() {
        var board = DealSource.fromSlug(source);
        String url = UJU.equals(provider) ? originUrl : link;
        return board == null || url == null ? null : board.id(url);
    }

    boolean hasOriginalLink() {
        return boardId() != null;
    }

    static String sheetLink(String key) {
        return "https://hotdealsheet.com/deal/" + UriUtils.encode(key, StandardCharsets.UTF_8);
    }

    String ledgerUrl() {
        if (SHEET.equals(provider)) return sheetLink(key);
        if (UJU.equals(provider) && key.matches("[0-9]{1,19}")) return "https://ujudeal.com/deal/" + key;
        return null;
    }

    String sourceUrl() {
        if (UjuOrigin.GOLD_BOX.equals(source)) {
            var origin = UjuOrigin.fromUrl(originUrl);
            return origin != null && source.equals(origin.site()) ? origin.url() : null;
        }
        var board = DealSource.fromSlug(source);
        String number = postNumber();
        return board != null && number != null ? board.link(number) : null;
    }

    Deal asExpired() {
        return new Deal(provider, key, source, title, link, currency, price, shipping, merchant, category, postedAt, true, thumbnail, originUrl, productKey, purchaseUrl);
    }

    Deal withThumbnail(String url) {
        return new Deal(provider, key, source, title, link, currency, price, shipping, merchant, category, postedAt, expired, url, originUrl, productKey, purchaseUrl);
    }

    Deal withOrigin(UjuOrigin origin) {
        if (!UJU.equals(provider) || origin == null) return this;
        return new Deal(provider, key, origin.site(), title, link, currency, price, shipping, merchant,
                category, postedAt, expired, thumbnail, origin.url(), productKey, purchaseUrl);
    }

    Deal withProduct(String product) {
        if (product == null) return this;
        return new Deal(provider, key, source, title, link, currency, price, shipping, merchant, category,
                postedAt, expired, thumbnail, originUrl, product, purchaseUrl);
    }

    Deal withPurchase(String url) {
        if (url == null) return this;
        return new Deal(provider, key, source, title, link, currency, price, shipping, merchant, category,
                postedAt, expired, thumbnail, originUrl, productKey, url);
    }

    boolean fresh(LocalDateTime now) {
        return !expired && !postedAt.isBefore(now.minusHours(1)) && !postedAt.isAfter(now.plusMinutes(2));
    }

    static String ledger(String provider) {
        return switch (provider) {
            case SHEET -> "핫딜시트";
            case UJU -> "우주딜";
            default -> "직접 수집";
        };
    }

    static String origin(String source) {
        if (UjuOrigin.GOLD_BOX.equals(source)) return UjuOrigin.GOLD_BOX_LABEL;
        var board = DealSource.fromSlug(source);
        return board == null ? "미확인" : board.label;
    }

    String site() {
        return origin(source);
    }
}
