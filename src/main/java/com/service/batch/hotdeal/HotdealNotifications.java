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
    private static final int MESSAGE_LIMIT = 15_000;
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
        boolean dm = settings.canPublish(true);
        if (!channel && !dm) return 0;
        var outbox = outboxes.getIfAvailable();
        if (outbox == null) throw new IllegalStateException("Hotdeal outbox unavailable");
        var pending = store.pending(now, channel, dm, settings.isPublishFallback());
        if (pending.isEmpty()) {
            HotdealEvents.dm(dm, 0, 0);
            return 0;
        }

        var skipped = new ArrayList<HotdealStore.Duplicate>();
        var products = store.verifiedProducts();
        Map<String, List<Seen>> recent = new HashMap<>();
        for (var sent : store.recentlyQueued(now, pending)) {
            recent.computeIfAbsent(sent.channel(), key -> new ArrayList<>())
                    .add(new Seen(sent.id(), HotdealMatch.resolve(sent.deal(), products), sent.exactOnly()));
        }
        int deliveries = queueChannel(pending, recent.getOrDefault(HotdealDigest.CHANNEL, List.of()),
                products, skipped, outbox, now);
        var grouped = new LinkedHashMap<Target, List<Row>>();
        List<Rule> rules = pending.stream().anyMatch(Item::dm) ? rules() : List.of();
        int matches = 0;
        for (var item : pending) {
            if (!item.dm() || rules.isEmpty()) continue;
            var title = new HotdealKeywords.Candidate(item.deal());
            var recipients = new LinkedHashMap<String, Hit>();
            for (var rule : rules) {
                var match = rule.keywords().match(title);
                if (match == HotdealKeywords.Match.NONE) continue;
                var prior = recipients.get(rule.channel());
                if (prior == null || match.compareTo(prior.match()) < 0) {
                    recipients.put(rule.channel(), new Hit(rule, match));
                }
            }
            if (recipients.isEmpty()) continue;
            matches += recipients.size();
            var candidate = new Seen(item.id(), HotdealMatch.resolve(item.deal(), products));
            for (var hit : recipients.values()) {
                var rule = hit.rule();
                var seen = recent.computeIfAbsent(rule.channel(), key -> new ArrayList<>());
                if (duplicate(candidate, seen, true, skipped) >= 0) continue;
                seen.add(candidate);
                var target = new Target(rule.channel(), item.fallback());
                grouped.computeIfAbsent(target, key -> new ArrayList<>())
                        .add(new Row(item, hit.match().describe(rule.keyword())));
            }
        }
        HotdealEvents.dm(dm, matches, grouped.values().stream().mapToInt(List::size).sum());
        for (var entry : grouped.entrySet()) {
            var target = entry.getKey();
            var rows = entry.getValue();
            for (int start = 0; start < rows.size();) {
                int end = Math.min(start + 5, rows.size());
                String message = render(rows.subList(start, end), true);
                while (message.length() > MESSAGE_LIMIT && end > start + 1) {
                    message = render(rows.subList(start, --end), true);
                }
                if (message.length() > MESSAGE_LIMIT) throw new IllegalStateException("Oversized hotdeal DM row");
                String id = outbox.enqueueHotdealDm(target.channel(), target.fallback(), message);
                for (Row row : rows.subList(start, end)) store.reserved(row.item(), target.channel(), id, now);
                start = end;
                deliveries++;
            }
        }
        store.duplicates(skipped, now);
        store.processed(pending);
        return deliveries;
    }

    private record Seen(long id, HotdealMatch match, boolean exactOnly) {
        Seen(long id, HotdealMatch match) { this(id, match, false); }
    }

    private static int duplicate(Seen candidate, List<Seen> seen, boolean dm, List<HotdealStore.Duplicate> skipped) {
        int found = -1;
        HotdealMatch.Reason best = null;
        for (int i = 0; i < seen.size(); i++) {
            var reason = candidate.match().compare(seen.get(i).match());
            if (seen.get(i).exactOnly() && reason != HotdealMatch.Reason.POST) continue;
            if (reason != null && (best == null || reason.ordinal() < best.ordinal())) {
                best = reason;
                found = i;
                if (best == HotdealMatch.Reason.POST) break;
            }
        }
        if (found >= 0) skipped.add(new HotdealStore.Duplicate(candidate.id(), seen.get(found).id(), dm, best));
        return found;
    }

    private int queueChannel(List<Item> pending, List<Seen> recent, Map<String, String> products,
                             List<HotdealStore.Duplicate> skipped, MattermostOutbox outbox, LocalDateTime now) {
        var candidates = pending.stream().filter(Item::channel).sorted(Comparator.comparing(Item::fallback)).toList();
        if (candidates.isEmpty()) return 0;
        var selected = new ArrayList<Row>();
        var batchKeys = new ArrayList<Seen>();
        for (var item : candidates) {
            Deal deal = item.deal();
            var candidate = new Seen(item.id(), HotdealMatch.resolve(deal, products));
            if (duplicate(candidate, recent, false, skipped) >= 0) continue;
            int match = duplicate(candidate, batchKeys, false, skipped);
            if (match < 0) {
                selected.add(new Row(item, ""));
                batchKeys.add(candidate);
            } else if (deal.thumbnail() != null) {
                var row = selected.get(match);
                Item first = row.item();
                if (first.deal().thumbnail() == null) {
                    var enriched = first.deal().withThumbnail(deal.thumbnail());
                    selected.set(match, new Row(new Item(first.id(), enriched, first.fallback(), true, false),
                            ""));
                }
            }
        }
        selected.sort(Comparator.comparing((Row row) -> row.item().deal().postedAt()).reversed());
        var parts = new ArrayList<List<Row>>();
        for (int start = 0; start < selected.size();) {
            int end = Math.min(start + HotdealDigest.MAX_ITEMS, selected.size());
            // At most one part per item. Reserve enough space for the widest possible page counter.
            while (end > start && digest(selected.subList(start, end), selected.size(), selected.size(), now).length() > MESSAGE_LIMIT) {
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
            for (Row row : batch) store.reserved(row.item(), HotdealDigest.CHANNEL, id, now);
        }
        HotdealEvents.digest(selected.size(), candidates.size() - selected.size(),
                selected.stream().filter(row -> row.item().deal().thumbnail() != null).count());
        return parts.size();
    }

    private record Rule(String channel, String keyword, HotdealKeywords keywords) {}
    private record Hit(Rule rule, HotdealKeywords.Match match) {}

    private List<Rule> rules() {
        var result = new ArrayList<Rule>();
        for (var rule : subscriptions.findBySendYn("n")) {
            var terms = HotdealQuery.storedKeywords(rule.getKeyword());
            if (terms.isEmpty()) continue;
            Arrays.stream(MemberEnum.values()).filter(m -> m != MemberEnum.SYSTEM && m.getTarget().equals(rule.getTarget()))
                    .map(MemberEnum::getDirectChannelId).filter(id -> id != null && !id.isBlank()).findFirst()
                    .ifPresent(id -> result.add(new Rule(id, rule.getKeyword(), new HotdealKeywords(terms))));
        }
        return result;
    }

    static boolean same(Deal left, Deal right) {
        return new HotdealMatch(left).compare(new HotdealMatch(right)) != null;
    }

    private static String digest(List<Row> rows, int part, int parts, LocalDateTime now) {
        String page = parts == 1 ? "" : " · " + part + "/" + parts;
        return "**새 핫딜 " + rows.size() + "건**" + page + " · " + TIME.format(now) + " 기준 · " + HotdealDigest.INTERVAL_MINUTES
                + "분 간격\n\n" + render(rows, false)
                + "\n\n한국시간 · 봇 채널에서 더 보기 `$핫딜 0 10` · 결제 전 판매처에서 가격과 구매 조건을 확인해 주세요.";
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
        String destination = deal.purchaseUrl() != null ? deal.purchaseUrl() : deal.link();
        var cells = new ArrayList<>(List.of(first, link(shortTitle(deal.title()), destination), amount(deal.price(), deal.currency()),
                BigDecimal.ZERO.equals(deal.shipping()) ? "무료" : amount(deal.shipping(), deal.currency()),
                deal.merchant(), link(Deal.ledger(deal.provider()), deal.ledgerUrl()), link(deal.site(), deal.sourceUrl())));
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
    private record Target(String channel, boolean fallback) {}
}
