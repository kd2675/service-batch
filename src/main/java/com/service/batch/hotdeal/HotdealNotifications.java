package com.service.batch.hotdeal;

import com.service.batch.cron.writer.MattermostOutbox;
import com.service.batch.database.crawling.entity.HotdealAlimEntity;
import com.service.batch.database.crawling.repository.HotdealAlimEntityREP;
import com.service.batch.hotdeal.HotdealStore.Item;
import com.service.batch.service.webhook.api.vo.MemberEnum;
import com.service.batch.utils.MattermostTable;
import com.service.batch.utils.enums.ChannelEnum;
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
        boolean channel = settings.canPublish(false);
        boolean dm = settings.canPublish(true);
        if (!channel && !dm) return 0;
        var pending = store.pending(now, channel, dm, settings.isPublishFallback());
        if (pending.isEmpty()) return 0;
        var outbox = outboxes.getIfAvailable();
        if (outbox == null) {
            throw new IllegalStateException("Hotdeal notifications require batch.dispatch.enabled");
        }
        List<HotdealAlimEntity> rules = pending.stream().anyMatch(Item::dm) ? subscriptions.findBySendYn("n") : List.of();
        var grouped = new LinkedHashMap<Target, List<Row>>();
        Map<String, List<Deal>> recent = new HashMap<>();
        for (var sent : store.recentlyQueued(now)) {
            recent.computeIfAbsent(sent.channel(), key -> new ArrayList<>()).add(sent.deal());
        }
        for (var item : pending) {
            if (item.channel()) {
                add(new Target(ChannelEnum.MATTERMOST_CHANNEL_HOTDEAL.getValue(), false, item.fallback()),
                        new Row(item, ""), grouped, recent);
            }
            if (!item.dm()) continue;
            for (var rule : rules) {
                String keyword = rule.getKeyword();
                if (keyword == null || keyword.isBlank()) continue;
                var deal = item.deal();
                if (!deal.title().contains(keyword) && !deal.merchant().equals(keyword) && !deal.site().equals(keyword)) continue;
                Arrays.stream(MemberEnum.values()).filter(member -> member.getTarget().equals(rule.getTarget()))
                        .map(MemberEnum::getDirectChannelId).filter(id -> id != null && !id.isBlank()).findFirst()
                        .ifPresent(id -> add(new Target(id, true, item.fallback()), new Row(item, keyword), grouped, recent));
            }
        }

        int deliveries = 0;
        for (var entry : grouped.entrySet()) {
            var target = entry.getKey();
            var rows = entry.getValue();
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

    static String render(List<Row> rows, boolean dm) {
        var table = new MattermostTable(center(dm ? "키워드" : "시각"), left("상품"), right("가격"), right("배송비"),
                center("판매처"), center("출처"));
        for (Row row : rows) {
            Deal deal = row.item().deal();
            table.row(dm ? row.keyword() : TIME.format(deal.postedAt()), link(deal.title(), deal.link()),
                    amount(deal.price(), deal.currency()), BigDecimal.ZERO.equals(deal.shipping()) ? "무료" : amount(deal.shipping(), deal.currency()),
                    deal.merchant(), deal.site());
        }
        return table.render();
    }

    private static String amount(BigDecimal value, String currency) {
        if (value == null) return "미상";
        NumberFormat number = NumberFormat.getNumberInstance(Locale.KOREA);
        number.setMaximumFractionDigits(4);
        return number.format(value) + ("KRW".equals(currency) ? "원" : " " + currency);
    }

    @Transactional("crawlingTransactionManager")
    public void cleanup() {
        if (settings.isEnabled()) store.cleanup(LocalDateTime.now(Deal.SEOUL));
    }

    record Row(Item item, String keyword) {}
    private record Target(String channel, boolean dm, boolean fallback) {
        String category() {
            return (fallback ? "hotdeal-fallback" : "hotdeal-feed") + (dm ? "-dm" : "");
        }
    }
}
