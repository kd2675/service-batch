package com.service.batch.hotdeal;

import com.service.batch.cron.writer.MattermostOutbox;
import com.service.batch.database.crawling.repository.HotdealAlimEntityREP;
import com.service.batch.hotdeal.HotdealStore.Item;
import com.service.batch.service.webhook.api.vo.MemberEnum;
import com.service.batch.utils.MattermostTable;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.text.NumberFormat;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import static com.service.batch.utils.MattermostTable.Column.*;
import static com.service.batch.utils.MattermostTable.link;

@Service
@RequiredArgsConstructor
public class HotdealNotifications {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm");
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm");
    private static final Pattern GRAPHEME = Pattern.compile("\\X");
    private static final int TITLE_LIMIT = 36;
    private final HotdealStore store;
    private final HotdealSettings settings;
    private final HotdealAlimEntityREP subscriptions;
    private final ObjectProvider<MattermostOutbox> outboxes;

    @Transactional("crawlingTransactionManager")
    public int queue() {
        if (!settings.isEnabled()) return 0;
        return queue(LocalDateTime.now(Deal.SEOUL));
    }

    int queue(LocalDateTime now) {
        boolean channel = settings.canPublish(false) && !store.digestQueued(now);
        var outbox = outboxes.getIfAvailable();
        boolean dm = settings.canPublish(true) && outbox != null && outbox.isShared();
        if (!channel && !dm) {
            if (settings.canPublish(true)) throw new IllegalStateException("Automatic DM requires batch.dispatch.enabled");
            return 0;
        }
        var pending = store.pending(now, channel, dm, settings.isPublishFallback());
        if (pending.isEmpty()) return 0;
        if (outbox == null) {
            throw new IllegalStateException("Hotdeal channel outbox unavailable");
        }
        List<Rule> rules = pending.stream().anyMatch(Item::dm) ? rules() : List.of();
        var grouped = new LinkedHashMap<Target, List<Row>>();
        Map<String, List<Deal>> recent = new HashMap<>();
        for (var sent : store.recentlyQueued(now)) {
            recent.computeIfAbsent(sent.channel(), key -> new ArrayList<>()).add(sent.deal());
        }
        int deliveries = queueChannel(pending, recent.getOrDefault(HotdealDigest.CHANNEL, List.of()), outbox, now);
        for (var item : pending) {
            if (!item.dm()) continue;
            for (var rule : rules) {
                if (HotdealQuery.matches(item.deal(), rule.terms())) {
                    add(new Target(rule.channel(), item.fallback()), new Row(item, rule.keyword()), grouped, recent);
                }
            }
        }

        for (var entry : grouped.entrySet()) {
            var target = entry.getKey();
            var rows = entry.getValue();
            for (int start = 0; start < rows.size(); start += 5) {
                var batch = rows.subList(start, Math.min(start + 5, rows.size()));
                String id = outbox.enqueue(target.channel(), target.category(), render(batch, true));
                for (Row row : batch) store.reserved(row.item().id(), target.channel(), id, now);
                deliveries++;
            }
        }
        store.processed(pending);
        return deliveries;
    }

    private int queueChannel(List<Item> pending, List<Deal> recent, MattermostOutbox outbox, LocalDateTime now) {
        // Prefer a known community and its original link, even if the other ledger was seen later.
        var candidates = pending.stream().filter(Item::channel).sorted(Comparator.comparing(Item::fallback)).toList();
        if (candidates.isEmpty()) return 0;
        var selected = new ArrayList<Row>();
        for (var item : candidates) {
            Deal deal = item.deal();
            if (recent.stream().anyMatch(sent -> same(sent, deal))) continue;
            int match = 0;
            while (match < selected.size() && !same(selected.get(match).item().deal(), deal)) match++;
            if (match == selected.size()) {
                selected.add(new Row(item, ""));
            } else if (deal.thumbnail() != null) {
                Item first = selected.get(match).item();
                if (first.deal().thumbnail() == null) {
                    var enriched = first.deal().withThumbnail(deal.thumbnail());
                    selected.set(match, new Row(new Item(first.id(), enriched, first.fallback(), true, first.dm()), ""));
                }
            }
        }
        selected.sort(Comparator.comparing((Row row) -> row.item().deal().postedAt()).reversed());
        var parts = new ArrayList<List<Row>>();
        for (int start = 0; start < selected.size();) {
            int end = Math.min(start + HotdealDigest.MAX_ITEMS, selected.size());
            // At most one part per item. Reserve enough space for the widest possible page counter.
            while (end > start && digest(selected.subList(start, end), selected.size(), selected.size(), now).length() > 15000) {
                end--;
            }
            if (end == start) throw new IllegalStateException("Oversized hotdeal row");
            parts.add(selected.subList(start, end));
            start = end;
        }
        for (int part = 0; part < parts.size(); part++) {
            var batch = parts.get(part);
            String id = outbox.enqueueDigest(now, part, batch.stream().anyMatch(row -> row.item().fallback()),
                    digest(batch, part + 1, parts.size(), now));
            for (Row row : batch) store.reserved(row.item().id(), HotdealDigest.CHANNEL, id, now);
        }
        HotdealEvents.digest(selected.size(), candidates.size() - selected.size(),
                selected.stream().filter(row -> row.item().deal().thumbnail() != null).count());
        return parts.size();
    }

    private record Rule(String channel, String keyword, List<String> terms) {}

    private List<Rule> rules() {
        var result = new ArrayList<Rule>();
        for (var rule : subscriptions.findBySendYn("n")) {
            var terms = HotdealQuery.storedKeywords(rule.getKeyword());
            if (terms.isEmpty()) continue;
            Arrays.stream(MemberEnum.values()).filter(m -> m != MemberEnum.SYSTEM && m.getTarget().equals(rule.getTarget()))
                    .map(MemberEnum::getDirectChannelId).filter(id -> id != null && !id.isBlank()).findFirst()
                    .ifPresent(id -> result.add(new Rule(id, rule.getKeyword(), terms)));
        }
        return result;
    }

    private static void add(Target target, Row row, Map<Target, List<Row>> grouped, Map<String, List<Deal>> recent) {
        var seen = recent.computeIfAbsent(target.channel(), key -> new ArrayList<>());
        Deal candidate = row.item().deal();
        if (seen.stream().anyMatch(deal -> same(deal, candidate))) return;
        grouped.computeIfAbsent(target, key -> new ArrayList<>()).add(row);
        seen.add(candidate);
    }

    static boolean same(Deal left, Deal right) {
        if (left.link().equals(right.link())) return true;
        if (left.provider().equals(right.provider()) && left.key().equals(right.key())) return true;
        if (left.source().equals(right.source()) && !Deal.UJU.equals(left.source())) {
            if (left.hasOriginalLink() && right.hasOriginalLink()) return false;
            if (sameBoardId(left, right) || sameBoardId(right, left)) return true;
        }
        if (!left.currency().equals(right.currency())) return false;
        if (left.price() != null && right.price() != null && !left.price().equals(right.price())) return false;
        if (left.shipping() != null && right.shipping() != null && !left.shipping().equals(right.shipping())) return false;
        String a = left.comparableMerchant();
        String b = right.comparableMerchant();
        if (!a.isEmpty() && !b.isEmpty() && !a.equals(b)) return false;
        boolean priceMatch = left.price() != null && left.price().equals(right.price());
        if (left.comparableTitle().equals(right.comparableTitle())) {
            return left.source().equals(right.source()) || priceMatch
                    || !a.isEmpty() && a.equals(b) && left.title().equals(right.title());
        }
        if (!priceMatch || !"KRW".equals(left.currency())) return false;
        String product = left.productTitle();
        return product.length() >= 5 && product.equals(right.productTitle());
    }

    private static boolean sameBoardId(Deal sheet, Deal direct) {
        return Deal.SHEET.equals(sheet.provider()) && direct.provider().equals(direct.source())
                && direct.key().matches("[0-9]{1,19}") && direct.hasOriginalLink()
                && sheet.key().endsWith("-" + direct.source().toLowerCase(Locale.ROOT) + "-" + direct.key());
    }

    private static String digest(List<Row> rows, int part, int parts, LocalDateTime now) {
        String page = parts == 1 ? "" : " · " + part + "/" + parts;
        return "**새 핫딜 " + rows.size() + "건**" + page + " · " + TIME.format(now) + " 기준 · " + HotdealDigest.INTERVAL_MINUTES
                + "분 간격\n\n" + render(rows, false)
                + "\n\n한국시간 · 봇 채널에서 더 보기 `$핫딜 0 10` · 가격과 판매 여부는 원문에서 확인해 주세요.";
    }

    static String render(List<Row> rows, boolean dm) {
        boolean images = !dm && rows.stream().anyMatch(row -> row.item().deal().thumbnail() != null);
        var table = table(dm, images);
        for (Row row : rows) {
            Deal deal = row.item().deal();
            append(table, deal, dm ? row.keyword() : CLOCK.format(deal.postedAt()), images);
        }
        return table.render();
    }

    static String results(List<Deal> deals) {
        boolean images = deals.stream().anyMatch(deal -> deal.thumbnail() != null);
        var table = table(false, images);
        for (Deal deal : deals) append(table, deal, TIME.format(deal.postedAt()), images);
        return table.render();
    }

    static String shortTitle(String title) {
        var characters = GRAPHEME.matcher(title);
        for (int i = 1; i <= TITLE_LIMIT; i++) {
            if (!characters.find()) return title;
        }
        return characters.end() == title.length() ? title : title.substring(0, characters.start()).stripTrailing() + "…";
    }

    private static MattermostTable table(boolean dm, boolean images) {
        var columns = new ArrayList<>(List.of(center(dm ? "키워드" : "게시 시각"), left("상품"), right("가격"),
                right("배송비"), center("판매처"), center("원장 API"), center("출처")));
        if (images) columns.add(1, center("이미지"));
        return new MattermostTable(columns.toArray(MattermostTable.Column[]::new));
    }

    private static void append(MattermostTable table, Deal deal, String first, boolean images) {
        var cells = new ArrayList<>(List.of(first, link(shortTitle(deal.title()), deal.link()), amount(deal.price(), deal.currency()),
                BigDecimal.ZERO.equals(deal.shipping()) ? "무료" : amount(deal.shipping(), deal.currency()),
                deal.merchant(), Deal.ledger(deal.provider()), deal.site()));
        if (images) cells.add(1, MattermostTable.image(deal.thumbnail(), 56));
        table.row(cells.toArray());
    }

    private static String amount(BigDecimal value, String currency) {
        if (value == null) return "미상";
        NumberFormat number = NumberFormat.getNumberInstance(Locale.KOREA);
        number.setMaximumFractionDigits(4);
        return number.format(value) + ("KRW".equals(currency) ? "원" : " " + currency);
    }

    @Transactional("crawlingTransactionManager")
    public void cleanup() {
        if (!settings.isEnabled()) return;
        LocalDateTime now = LocalDateTime.now(Deal.SEOUL);
        if (outboxes.getIfAvailable() != null) store.cleanupDigests(now);
        store.cleanup(now);
    }

    record Row(Item item, String keyword) {}
    private record Target(String channel, boolean fallback) {
        String category() {
            return fallback ? "hotdeal-fallback-dm" : "hotdeal-feed-dm";
        }
    }
}
