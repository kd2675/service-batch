package com.service.batch.hotdeal;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** Only bounded codes and counts go to the operational event log. */
public final class HotdealEvents {
    private static final Logger EVENTS = LoggerFactory.getLogger("second.operations.batch");

    private HotdealEvents() {}

    static void snapshot(String feed, HotdealStore.State state, List<Deal> items, Set<String> existing, int gaps) {
        afterCommit(() -> {
            long added = items.stream().filter(item -> !existing.contains(item.key())).count();
            EVENTS.info("event=hotdeal_feed job=insHotdealJob result={} feed={} observed={} added={} gaps={} stale={}",
                    state.result(), feed, items.size(), added, gaps, state.stale().size());
            items.stream().collect(Collectors.groupingBy(Deal::source)).forEach((source, deals) ->
                    EVENTS.info("event=hotdeal_site job=insHotdealJob result=OBSERVED feed={} site={} observed={} added={}",
                            feed, source, deals.size(), deals.stream().filter(d -> !existing.contains(d.key())).count()));
            if ("STATUS".equals(feed) && "STALE".equals(state.result())) {
                state.stale().forEach(site -> EVENTS.info(
                        "event=hotdeal_site job=insHotdealJob result=STALE feed=STATUS site={} observed=0 added=0", site));
            }
        });
    }

    // Reallocate old observations only in the period containing the original first-seen time.
    // Counts stay out of labels, and no offer identifiers or URLs enter the event stream.
    static void resolved(LocalDateTime first, Map<String, Integer> counts) {
        long firstMs = first.atZone(Deal.SEOUL).toInstant().toEpochMilli();
        afterCommit(() -> {
            counts.forEach((site, count) -> resolution(site, count, firstMs));
            resolution(Deal.UJU, -counts.values().stream().mapToInt(Integer::intValue).sum(), firstMs);
        });
    }

    private static void resolution(String site, int delta, long firstMs) {
        EVENTS.info("event=hotdeal_site job=insHotdealJob result=RESOLVED feed=UJU site={} added={} first_ms={}",
                site, delta, firstMs);
    }

    static void digest(int selected, int duplicates, long images) {
        afterCommit(() -> EVENTS.info("event=hotdeal_digest job=sendHotdealJob result=SELECTED selected={} omitted=0 duplicates={} images={}",
                selected, duplicates, images));
    }

    static void duplicates(List<HotdealStore.Duplicate> skipped) {
        afterCommit(() -> skipped.stream().filter(row -> !row.dm()).forEach(row ->
                EVENTS.info("event=hotdeal_duplicate job=sendHotdealJob result={} item={} matched={}",
                        row.reason(), row.id(), row.matched())));
    }

    static void dm(boolean enabled, int matches, int selected) {
        afterCommit(() -> EVENTS.info("event=hotdeal_dm job=sendHotdealJob result=CHECKED enabled={} matched={} selected={}",
                enabled ? 1 : 0, matches, selected));
    }

    static void retention(String result, int count) {
        EVENTS.info("event=hotdeal_retention job=delSentHotdealJob result={} posts={}", result, count);
    }

    public enum Delivery { QUEUED, SENT, REVIEW }

    public static void confirmedDelay(LocalDateTime firstSeen) {
        long seconds = java.time.Duration.between(firstSeen, LocalDateTime.now(Deal.SEOUL)).getSeconds();
        if (seconds >= 0) EVENTS.info("event=hotdeal_delay job=sendHotdealJob result=SENT seconds={}", seconds);
    }

    // The confirmed, immutable table is authoritative even if the next poll edits the item.
    // Do not count the source, image or ledger link as a purchase, and never emit a URL.
    public static void confirmedLinks(String message) {
        var table = message.lines().filter(s -> s.startsWith("| ") && s.endsWith(" |"))
                .map(s -> s.substring(2, s.length() - 2).split(" \\| ", -1)).toList();
        if (table.size() < 2 || table.size() > HotdealDigest.MAX_ITEMS + 1) return;
        var header = java.util.Arrays.asList(table.getFirst());
        int product = header.indexOf("상품");
        int merchant = header.indexOf("판매처");
        if (product < 0 || merchant < 0 || !header.contains("원장 API")) return;
        var shops = new java.util.TreeMap<String, int[]>();
        for (var row : table.subList(1, table.size())) {
            if (row.length != header.size()) return;
            String cell = row[product];
            int start = cell.lastIndexOf("](");
            if (start < 0 || !cell.endsWith(")")) return;
            String shop = switch (row[merchant].replace(" ", "")) {
                case "쿠팡" -> "COUPANG";
                case "G마켓", "지마켓" -> "GMARKET";
                case "네이버", "스마트스토어" -> "NAVER";
                case "카카오", "카카오선물하기" -> "KAKAO";
                case "11번가" -> "ELEVEN";
                case "롯데온", "롯데ON" -> "LOTTE";
                case "29CM", "29cm" -> "CM29";
                default -> "OTHER";
            };
            var counts = shops.computeIfAbsent(shop, ignored -> new int[2]);
            counts[0]++;
            if (PurchaseLink.checked(cell.substring(start + 2, cell.length() - 1), null) != null) counts[1]++;
        }
        shops.forEach((shop, counts) -> EVENTS.info(
                "event=hotdeal_links job=sendHotdealJob result=SENT shop={} items={} direct={}",
                shop, counts[0], counts[1]));
    }

    public static void delivery(String category, Delivery result) {
        if (!category.startsWith("hotdeal-")) return;
        String target = category.endsWith("-dm") ? "DM" : "CHANNEL";
        afterCommit(() -> EVENTS.info("event=hotdeal_delivery job=sendHotdealJob result={} target={}", result, target));
    }

    private static void afterCommit(Runnable event) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive()) {
            event.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                event.run();
            }
        });
    }
}
