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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.service.batch.utils.MattermostTable.Column.*;
import static com.service.batch.utils.MattermostTable.link;

@Service
@RequiredArgsConstructor
public class HotdealNotifications {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm");
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm");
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
        for (var item : pending) {
            if (item.channel()) {
                add(new Target(HotdealDigest.CHANNEL, false, false),
                        new Row(item, ""), grouped, recent);
            }
            if (!item.dm()) continue;
            for (var rule : rules) {
                if (HotdealQuery.matches(item.deal(), rule.terms())) {
                    add(new Target(rule.channel(), true, item.fallback()), new Row(item, rule.keyword()), grouped, recent);
                }
            }
        }

        int deliveries = 0;
        for (var entry : grouped.entrySet()) {
            var target = entry.getKey();
            var rows = entry.getValue();
            if (!target.dm()) {
                // One bounded post even on catch-up. Overflow remains searchable and never creates a burst.
                int length = Math.min(HotdealDigest.MAX_ITEMS, rows.size());
                String message;
                List<Row> batch;
                do {
                    batch = rows.subList(0, length--);
                    message = digest(batch, rows.size(), now);
                } while (message.length() > 15000 && length > 0);
                if (message.length() > 15000) throw new IllegalStateException("Oversized hotdeal digest");
                String id = outbox.enqueueDigest(now, batch.stream().anyMatch(row -> row.item().fallback()), message);
                for (Row row : batch) store.reserved(row.item().id(), target.channel(), id, now);
                HotdealEvents.digest(batch.size(), rows.size() - batch.size());
                deliveries++;
                continue;
            }
            for (int start = 0; start < rows.size(); start += 5) {
                var batch = rows.subList(start, Math.min(start + 5, rows.size()));
                String id = outbox.enqueue(target.channel(), target.category(), render(batch, target.dm()));
                for (Row row : batch) store.reserved(row.item().id(), target.channel(), id, now);
                deliveries++;
            }
        }
        store.processed(pending);
        return deliveries;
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
        // Two verified, different posts on the same board outrank a similar title.
        if (left.source().equals(right.source()) && left.hasOriginalLink() && right.hasOriginalLink()) return false;
        if (!left.currency().equals(right.currency())) return false;
        if (!left.comparableTitle().equals(right.comparableTitle())) return false;
        if (left.price() != null && right.price() != null && !left.price().equals(right.price())) return false;
        if (left.shipping() != null && right.shipping() != null && !left.shipping().equals(right.shipping())) return false;
        if (!left.merchant().isBlank() && !right.merchant().isBlank()
                && !left.merchant().equalsIgnoreCase(right.merchant())) return false;
        return left.source().equals(right.source()) || left.price() != null && left.price().equals(right.price())
                && !left.merchant().isBlank() && left.merchant().equalsIgnoreCase(right.merchant());
    }

    private static String digest(List<Row> rows, int total, LocalDateTime now) {
        String count = rows.size() == total ? total + "건" : total + "건 중 최신 " + rows.size() + "건";
        return "**새 핫딜 " + count + "** · " + TIME.format(now) + " 기준 · " + HotdealDigest.INTERVAL_MINUTES
                + "분 간격\n\n" + render(rows, false)
                + "\n\n한국시간 · 봇 채널에서 더 보기 `$핫딜 0 10` · 가격과 판매 여부는 원문에서 확인해 주세요.";
    }

    static String render(List<Row> rows, boolean dm) {
        var table = table(dm);
        for (Row row : rows) {
            Deal deal = row.item().deal();
            append(table, deal, dm ? row.keyword() : CLOCK.format(deal.postedAt()));
        }
        return table.render();
    }

    static String results(List<Deal> deals) {
        var table = table(false);
        for (Deal deal : deals) append(table, deal, TIME.format(deal.postedAt()));
        return table.render();
    }

    private static MattermostTable table(boolean dm) {
        return new MattermostTable(center(dm ? "키워드" : "게시 시각"), left("상품"), right("가격"), right("배송비"),
                center("판매처"), center("원장 API"), center("출처"));
    }

    private static void append(MattermostTable table, Deal deal, String first) {
        table.row(first, link(deal.title(), deal.link()), amount(deal.price(), deal.currency()),
                BigDecimal.ZERO.equals(deal.shipping()) ? "무료" : amount(deal.shipping(), deal.currency()),
                deal.merchant(), Deal.ledger(deal.provider()), deal.site());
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
    private record Target(String channel, boolean dm, boolean fallback) {
        String category() {
            return fallback ? "hotdeal-fallback-dm" : "hotdeal-feed-dm";
        }
    }
}
