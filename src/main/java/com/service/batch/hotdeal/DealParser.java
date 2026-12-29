package com.service.batch.hotdeal;

import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.parser.Parser;
import org.springframework.web.util.UriUtils;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.service.batch.hotdeal.Deal.*;

@Slf4j
final class DealParser {
    private static final Pattern SOURCE_SUFFIX = Pattern.compile("-([a-z]+)-[0-9]+$");
    private static final Pattern ENTITY = Pattern.compile("&(?:[a-zA-Z][a-zA-Z0-9]{1,31}|#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6});");
    private static final Pattern UJU_PRICE_SUFFIX = Pattern.compile(" · (\\d{1,3}(?:,\\d{3})*|\\d+)원(?:\\(([^)]*)\\))?$");
    private static final DateTimeFormatter KOREAN_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    record Page(List<Deal> deals, String cursor) {}
    record Status(Set<String> stale, boolean ok) {}

    // Aggregators may retain HTML escapes in JSON and RSS text. Decode one layer
    // at ingestion only, never when reading stored deals, links or opaque IDs.
    private static String displayText(String raw) {
        if (raw.indexOf('&') < 0) return raw;
        // Even a fully escaped 512-character title fits in 33 characters per entity.
        if (raw.length() > 512 * 33) throw new IllegalArgumentException("Oversized display text");
        return ENTITY.matcher(raw).replaceAll(m -> Matcher.quoteReplacement(Parser.unescapeEntities(m.group(), false)));
    }

    static Status status(String body, LocalDateTime now) {
        JSONObject root = new JSONObject(body);
        LocalDateTime checked = iso(root.getString("checkedAt"));
        if (checked.isBefore(now.minusMinutes(10)) || checked.isAfter(now.plusMinutes(2))) {
            throw new IllegalArgumentException("Outdated status document");
        }
        var stale = new java.util.HashSet<String>();
        for (Object value : root.getJSONArray("stale")) {
            String code = value instanceof JSONObject source ? source.getString("slug") : value.toString();
            DealSource site = DealSource.fromSlug(code);
            if (site != null) stale.add(site.name());
        }
        for (Object value : root.getJSONArray("sources")) {
            if (!(value instanceof JSONObject source)) throw new IllegalArgumentException("Invalid source status");
            DealSource site = DealSource.fromSlug(source.getString("slug"));
            if (site != null && source.getLong("ageSeconds") >= root.getLong("staleAfterSeconds")) {
                stale.add(site.name());
            }
        }
        return new Status(Set.copyOf(stale), root.getBoolean("ok"));
    }

    static Page sheet(String json) {
        JSONObject root = new JSONObject(json);
        List<Deal> items = collect(root.getJSONArray("deals"), item -> {
            var site = DealSource.fromSlug(item.getString("sourceSlug"));
            if (site == null || !item.getBoolean("sourceIsActive")) return null;
            String key = item.getString("slug");
            if (!key.matches("[^/?#\\s\\\\]{1,512}") || key.equals(".") || key.equals("..")) return null;
            String currency = item.getString("currency");
            String title = displayText(item.getString("title"));
            String link = "https://hotdealsheet.com/deal/" + UriUtils.encode(key, StandardCharsets.UTF_8);
            return new Deal(SHEET, key, site.name(), title, link, currency,
                    sheetPrice(title, currency, amount(item, "price")), amount(item, "shippingFee"),
                    displayText(item.optString("merchant")), displayText(item.optString("category")),
                    LocalDateTime.ofInstant(Instant.ofEpochMilli(item.getLong("postedAt")), SEOUL),
                    item.optBoolean("isExpired"));
        });
        String cursor = root.optString("nextCursor");
        if (cursor.length() > 2048) throw new IllegalArgumentException("Invalid sheet cursor");
        return new Page(items, cursor);
    }

    static Deal detail(Deal original, String json) {
        JSONObject item = new JSONObject(json).getJSONObject("deal");
        DealSource source = DealSource.valueOf(original.source());
        if (!original.key().equals(item.getString("slug")) || source != DealSource.fromSlug(item.getString("sourceSlug"))) {
            throw new IllegalArgumentException("Mismatched deal identity");
        }
        String link = item.optString("sourceUrl");
        String id = link.startsWith("https://") ? source.id(link) : null;
        return new Deal(original.provider(), original.key(), original.source(), original.title(),
                id == null ? original.link() : source.link(id), original.currency(), original.price(), original.shipping(),
                original.merchant(), original.category(), original.postedAt(), original.expired() || item.getBoolean("isExpired"));
    }

    static List<Deal> uju(String json) {
        return collect(new JSONObject(json).getJSONArray("latest_deals"), item -> {
            String key = Long.toString(item.getLong("id"));
            String link = "https://ujudeal.com/deal/" + key;
            if (!link.equals(item.getString("url")) || key.startsWith("-")) return null;
            BigDecimal price = amount(item, "price_krw");
            BigDecimal shipping = amount(item, "shipping_krw");
            BigDecimal total = amount(item, "total_krw");
            if (price != null && shipping != null && total != null && price.add(shipping).compareTo(total) != 0) return null;
            return new Deal(UJU, key, UJU, displayText(item.getString("title")), link, "KRW", price, shipping,
                    displayText(item.optString("mall")), displayText(item.optString("category")),
                    iso(item.getString("observed_at")), false);
        });
    }

    private static BigDecimal amount(JSONObject item, String key) {
        Object value = item.get(key);
        if (value == JSONObject.NULL) return null;
        if (!(value instanceof Number number)) throw new IllegalArgumentException("Invalid amount");
        BigDecimal decimal = new BigDecimal(number.toString());
        if (decimal.scale() < -15 || decimal.scale() > 4 || decimal.precision() > 19) throw new IllegalArgumentException("Invalid amount");
        return decimal;
    }

    private static LocalDateTime iso(String raw) {
        return OffsetDateTime.parse(raw).atZoneSameInstant(SEOUL).toLocalDateTime();
    }

    private static List<Deal> collect(JSONArray rows, Function<JSONObject, Deal> parser) {
        Map<String, Deal> valid = new LinkedHashMap<>();
        for (int i = 0; i < rows.length(); i++) {
            try {
                Deal item = parser.apply(rows.getJSONObject(i));
                if (item != null) valid.putIfAbsent(item.key(), item);
            } catch (JSONException | DateTimeException | IllegalArgumentException malformedRow) {
                // One invalid item should not hide the rest of the page.
            }
        }
        return validated(valid, rows.length());
    }

    static List<Deal> rss(String provider, byte[] body) throws IOException {
        Document xml = Jsoup.parse(new ByteArrayInputStream(body), null, "", Parser.xmlParser());
        if (xml.selectFirst("rss > channel") == null) throw new IllegalArgumentException("Expected RSS");
        var entries = xml.select("rss > channel > item");
        Map<String, Deal> valid = new LinkedHashMap<>();
        for (Element row : entries) {
            try {
                String title = displayText(row.select("title").text());
                String link = row.select("link").text();
                String category = displayText(row.select("category").text());
                LocalDateTime time = ZonedDateTime.parse(row.select("pubDate").text(), DateTimeFormatter.RFC_1123_DATE_TIME)
                        .withZoneSameInstant(SEOUL).toLocalDateTime();
                String key;
                String site;
                if (SHEET.equals(provider)) {
                    String prefix = "https://hotdealsheet.com/deal/";
                    if (!link.startsWith(prefix)) continue;
                    key = UriUtils.decode(link.substring(prefix.length()), StandardCharsets.UTF_8);
                    var suffix = SOURCE_SUFFIX.matcher(key);
                    if (!suffix.find() || key.contains("/") || key.contains("?") || key.contains("#")) continue;
                    var origin = DealSource.fromSlug(suffix.group(1));
                    if (origin == null) continue;
                    site = origin.name();
                    link = prefix + UriUtils.encode(key, StandardCharsets.UTF_8);
                } else if (UJU.equals(provider)) {
                    if (!link.matches("https://ujudeal\\.com/deal/[0-9]+")) continue;
                    key = link.substring(link.lastIndexOf('/') + 1);
                    site = UJU;
                    var suffix = UJU_PRICE_SUFFIX.matcher(title);
                    if (suffix.find()) {
                        String original = title.substring(0, suffix.start());
                        Deal base = Deal.fromTitle(provider, key, site, original, link, category, time);
                        BigDecimal amount = new BigDecimal(suffix.group(1).replace(",", ""));
                        BigDecimal shipping = suffix.group(2) == null ? base.shipping() :
                                Deal.fromTitle(provider, key, site, suffix.group(2), link, category, time).shipping();
                        valid.put(key, new Deal(provider, key, site, original, link, "KRW", amount,
                                shipping, base.merchant(), category, time, false));
                        continue;
                    }
                } else {
                    DealSource origin = DealSource.valueOf(provider);
                    key = origin.id(link);
                    if (key == null) continue;
                    link = origin.link(key);
                    site = provider;
                }
                valid.putIfAbsent(key, Deal.fromTitle(provider, key, site, title, link, category, time));
            } catch (DateTimeException | IllegalArgumentException malformedRow) {
                // Never manufacture a posting time or follow an untrusted link.
            }
        }
        return validated(valid, entries.size());
    }

    static List<Deal> board(DealSource source, byte[] body) throws IOException {
        Document doc = Jsoup.parse(new ByteArrayInputStream(body), null, source.feed.toString());
        Map<String, Deal> valid = new LinkedHashMap<>();
        int candidates = 0;
        for (Element anchor : doc.select("a[href]")) {
            try {
                String key = source.id(anchor.attr("href"));
                if (key == null || valid.containsKey(key)) continue;
                Element row = anchor.closest("tr,li,article,.list_item,.vrow,.board-list");
                if (row == null || row.is(".notice,.is_notice")) continue;
                boolean closed = row.is(".expired,.closed") || row.selectFirst(".is_end,.end-deal") != null
                        || anchor.selectFirst("del,s") != null;
                Element named = anchor.selectFirst(".subject_fixed,.subject,.title");
                String title = (named == null ? anchor : named).text();
                if (title.length() < 4) continue;
                candidates++;
                Element posted = row.selectFirst("time[datetime],.timestamp,.date[title],[data-time]");
                if (posted == null) continue;
                String raw = posted.hasAttr("datetime") ? posted.attr("datetime")
                        : posted.hasAttr("data-time") ? posted.attr("data-time")
                        : posted.hasAttr("title") ? posted.attr("title") : posted.text();
                LocalDateTime at = boardTime(raw.strip());
                Deal item = Deal.fromTitle(source.name(), key, source.name(), title, source.link(key), "", at);
                valid.put(key, closed ? item.asExpired() : item);
            } catch (DateTimeException | IllegalArgumentException malformedRow) {
                // Board layouts vary. Ambiguous relative dates are not eligible.
            }
        }
        return validated(valid, candidates);
    }

    private static LocalDateTime boardTime(String value) {
        if (value.matches("[0-9]{10}")) return LocalDateTime.ofInstant(Instant.ofEpochSecond(Long.parseLong(value)), SEOUL);
        if (value.matches("[0-9]{13}")) return LocalDateTime.ofInstant(Instant.ofEpochMilli(Long.parseLong(value)), SEOUL);
        if (value.contains("T")) return iso(value);
        return LocalDateTime.parse(value, KOREAN_TIME);
    }

    private static List<Deal> validated(Map<String, Deal> valid, int count) {
        if (valid.isEmpty()) throw new IllegalArgumentException("Empty or unrecognized feed");
        if (valid.size() < count) log.info("Hotdeal filtered rows={} accepted={}", count - valid.size(), valid.size());
        return List.copyOf(valid.values());
    }

    private DealParser() {}
}
