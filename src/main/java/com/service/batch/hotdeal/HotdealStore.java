package com.service.batch.hotdeal;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Repository
class HotdealStore {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    @Autowired
    HotdealStore(@Qualifier("crawlingTransactionManager") PlatformTransactionManager manager) {
        this(Objects.requireNonNull(((JpaTransactionManager) manager).getDataSource()), manager);
    }

    HotdealStore(DataSource dataSource, PlatformTransactionManager manager) {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.setQueryTimeout(10);
        transaction = new TransactionTemplate(manager);
    }

    record State(String result, int failures, LocalDateTime success, LocalDateTime next, String etag, Set<String> stale) {
        static final State NEW = new State("NEW", 0, null, null, null, Set.of());

        boolean due(LocalDateTime now) {
            return !result.endsWith("DENIED") && (next == null || !now.isBefore(next));
        }

        boolean restricted(LocalDateTime now) {
            return !due(now) && (result.endsWith("DENIED") || result.equals("THROTTLED"));
        }
    }

    State state(String feed) {
        return jdbc.query("SELECT * FROM HOTDEAL_SOURCE_STATE WHERE feed = ?", (rs, index) -> {
            String stale = rs.getString("stale_sources");
            return new State(rs.getString("result"), rs.getInt("failure_count"),
                    rs.getObject("last_success_at", LocalDateTime.class), rs.getObject("next_attempt_at", LocalDateTime.class),
                    rs.getString("etag"), stale.isBlank() ? Set.of() : Set.copyOf(Arrays.asList(stale.split(","))));
        }, feed).stream().findFirst().orElse(State.NEW);
    }

    void record(String feed, LocalDateTime now, State state) {
        writeState(feed, now, state);
        HotdealEvents.snapshot(feed, state, List.of(), Set.of(), 0);
    }

    private void writeState(String feed, LocalDateTime now, State state) {
        String stale = String.join(",", state.stale());
        jdbc.update("""
                INSERT INTO HOTDEAL_SOURCE_STATE
                  (feed, result, failure_count, last_attempt_at, last_success_at, next_attempt_at, etag, stale_sources)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE result=?, failure_count=?, last_attempt_at=?, last_success_at=?,
                  next_attempt_at=?, etag=?, stale_sources=?
                """, feed, state.result(), state.failures(), now, state.success(), state.next(), state.etag(), stale,
                state.result(), state.failures(), now, state.success(), state.next(), state.etag(), stale);
    }

    Set<String> knownKeys(List<Deal> page, LocalDateTime through) {
        return existingKeys(page, through);
    }

    // The batch job holds a shared MySQL named lock across workers. Compare before
    // upsert so a re-observed RSS row, update or replay is never counted as a new row.
    private Set<String> existingKeys(List<Deal> page, LocalDateTime through) {
        if (page.isEmpty()) return Set.of();
        String marks = String.join(",", java.util.Collections.nCopies(page.size(), "?"));
        var args = new ArrayList<Object>();
        args.add(page.getFirst().provider());
        String filter = "";
        if (through != null) {
            filter = " AND is_fallback=FALSE AND first_seen_at <= ?";
            args.add(through);
        }
        page.forEach(deal -> args.add(deal.key()));
        return Set.copyOf(jdbc.queryForList("SELECT external_key FROM HOTDEAL_ITEM WHERE provider=?"
                + filter + " AND external_key IN (" + marks + ")", String.class, args.toArray()));
    }

    List<String> gaps() {
        return jdbc.queryForList("SELECT next_cursor FROM HOTDEAL_SHEET_GAP ORDER BY queue_position", String.class);
    }

    private void replaceGaps(List<String> gaps) {
        jdbc.update("DELETE FROM HOTDEAL_SHEET_GAP");
        for (int i = 0; i < gaps.size(); i++) {
            jdbc.update("INSERT INTO HOTDEAL_SHEET_GAP (queue_position, next_cursor) VALUES (?,?)", i, gaps.get(i));
        }
    }

    record Publication(boolean fallback, boolean waitForJson, boolean channel, boolean dm) {}
    record Progress(List<String> gaps, State pageAttempt) {}

    void snapshot(String feed, List<Deal> items, LocalDateTime now, State state,
                  Publication publication, Progress progress) {
        transaction.executeWithoutResult(status -> {
            var existing = existingKeys(items, null);
            if (!items.isEmpty()) saveItems(feed, items, now, publication);
            if (progress != null) {
                replaceGaps(progress.gaps());
                if (progress.pageAttempt() != null) record("SHEET_PAGE", now, progress.pageAttempt());
            }
            writeState(feed, now, state);
            List<Deal> observed = items;
            if (Deal.UJU.equals(feed) || "UJU_RSS".equals(feed)) {
                resolveUjuOrigins();
                // RSS and a missing or stale card must not downgrade a previously verified source.
                if (!items.isEmpty() && !existing.isEmpty()) {
                    String marks = String.join(",", java.util.Collections.nCopies(items.size(), "?"));
                    observed = jdbc.query("SELECT * FROM HOTDEAL_ITEM WHERE provider='UJU' AND external_key IN (" + marks + ")",
                            (rs, index) -> read(rs), items.stream().map(Deal::key).toArray());
                }
            }
            HotdealEvents.snapshot(feed, state, observed, existing, progress == null ? 0 : progress.gaps().size());
        });
    }

    // The original URL is immutable evidence. Only a previously unknown source can be promoted.
    // Historical links and subsequently matched cards take the same transactional path.
    private void resolveUjuOrigins() {
        record Unresolved(long id, String url, LocalDateTime first) {}
        var rows = jdbc.query("""
                SELECT id, origin_url, first_seen_at FROM HOTDEAL_ITEM
                WHERE provider='UJU' AND source_site='UJU' AND origin_url IS NOT NULL
                ORDER BY first_seen_at, id FOR UPDATE
                """, (rs, index) -> new Unresolved(rs.getLong(1), rs.getString(2), rs.getObject(3, LocalDateTime.class)));
        var counts = new LinkedHashMap<LocalDateTime, Map<String, Integer>>();
        for (var row : rows) {
            var origin = UjuOrigin.fromUrl(row.url());
            if (origin == null || !origin.url().equals(row.url())) continue;
            int updated = jdbc.update("""
                    UPDATE HOTDEAL_ITEM SET source_site=?, post_key=? WHERE id=? AND provider='UJU'
                      AND source_site='UJU' AND origin_url=?
                    """, origin.site(), origin.postKey(), row.id(), row.url());
            if (updated == 1) counts.computeIfAbsent(row.first(), key -> new LinkedHashMap<>())
                    .merge(origin.site(), 1, Integer::sum);
        }
        counts.forEach(HotdealEvents::resolved);
    }

    private void saveItems(String feed, List<Deal> items, LocalDateTime now, Publication publication) {
        // Only a first, fresh RSS observation made while a target was enabled can become
        // eligible on JSON confirmation. A replay, baseline or delivered row never rearms it.
        boolean sheet = Deal.SHEET.equals(feed);
        boolean rss = feed.endsWith("_RSS");
        String update = "last_seen_at=?, is_expired=(is_expired OR ?), post_key=COALESCE(post_key,?)";
        if (!rss) {
            update += ", title=?, currency=?, price_amount=?, shipping_amount=?, merchant=?, category=?, posted_at=?,"
                    + " thumbnail_url=COALESCE(?,thumbnail_url)";
        }
        if (Deal.UJU.equals(feed)) {
            // A missing card cannot replace verified evidence. A conflicting or invalid card
            // must not direct the original post to a different seller or product.
            update += """
                    , purchase_url=CASE WHEN ? IS NULL THEN purchase_url
                        WHEN origin_url IS NOT NULL AND origin_url<>? THEN NULL
                        WHEN product_key IS NOT NULL AND product_key<>COALESCE(?, '') THEN NULL
                        ELSE ? END,
                      origin_url=COALESCE(origin_url,?), product_key=COALESCE(product_key,?)
                    """;
        }
        if (sheet) {
            update += """
                    , link=CASE WHEN ? THEN ? ELSE link END,
                      channel_pending=(channel_pending OR (channel_on_confirmation AND ?)),
                      dm_pending=(dm_pending OR (dm_on_confirmation AND ?)),
                      channel_on_confirmation=FALSE, dm_on_confirmation=FALSE, is_fallback=FALSE
                    """;
        }
        var rows = new ArrayList<Object[]>(items.size());
        for (Deal item : items) {
            boolean fresh = item.fresh(now);
            boolean channel = publication.channel() && !item.expired() && (!publication.waitForJson() || fresh);
            boolean dm = fresh && publication.dm();
            boolean wait = publication.waitForJson();
            var args = new ArrayList<Object>(Arrays.asList(item.provider(), item.key(), item.source(),
                    item.title(), item.link(), item.currency(), item.price(), item.shipping(), item.merchant(), item.category(),
                    item.postedAt(), now, now, publication.fallback(), item.expired(), channel && !wait, dm && !wait,
                    channel && wait, dm && wait, item.thumbnail(), item.originUrl(), item.productKey(), item.postKey(),
                    item.purchaseUrl(), now, item.expired(), item.postKey()));
            if (!rss) {
                args.addAll(Arrays.asList(item.title(), item.currency(), item.price(), item.shipping(),
                        item.merchant(), item.category(), item.postedAt(), item.thumbnail()));
            }
            if (Deal.UJU.equals(feed)) {
                args.addAll(Arrays.asList(item.originUrl(), item.originUrl(), item.productKey(), item.purchaseUrl(),
                        item.originUrl(), item.productKey()));
            }
            if (sheet) args.addAll(List.of(item.hasOriginalLink(), item.link(), fresh, fresh));
            rows.add(args.toArray());
        }
        jdbc.batchUpdate("""
                INSERT INTO HOTDEAL_ITEM (provider, external_key, source_site, title, link, currency, price_amount,
                  shipping_amount, merchant, category, posted_at, first_seen_at, last_seen_at,
                  is_fallback, is_expired, channel_pending, dm_pending, channel_on_confirmation, dm_on_confirmation,
                  thumbnail_url, origin_url, product_key, post_key, purchase_url)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE
                """ + update, rows);
        var expired = items.stream().filter(Deal::expired)
                .map(item -> new Object[]{item.provider(), item.key()}).toList();
        if (!expired.isEmpty()) {
            jdbc.batchUpdate("""
                    UPDATE HOTDEAL_ITEM SET channel_pending=FALSE, dm_pending=FALSE,
                        channel_on_confirmation=FALSE, dm_on_confirmation=FALSE
                    WHERE provider=? AND external_key=?
                    """, expired);
        }
    }

    record Item(long id, Deal deal, boolean fallback, boolean channel, boolean dm) {}
    record Sent(long id, String channel, Deal deal, boolean exactOnly) {}
    record Duplicate(long id, long matched, boolean dm, HotdealMatch.Reason reason) {}

    List<Deal> search(HotdealQuery query, LocalDateTime now) {
        var sql = new StringBuilder("""
                SELECT * FROM HOTDEAL_ITEM
                WHERE is_expired=FALSE AND posted_at BETWEEN ? AND ?
                """);
        var args = new ArrayList<Object>();
        args.add(now.minusDays(7));
        args.add(now);
        for (String term : query.terms()) {
            String provider = HotdealQuery.provider(term);
            String source = HotdealQuery.source(term);
            if (!provider.isEmpty()) {
                sql.append(" AND provider=?");
                args.add(provider);
            } else if (!source.isEmpty()) {
                sql.append(" AND source_site=?");
                args.add(source);
            } else {
                // LOCATE keeps wildcards such as '%' and '_' literal, also on the binary MySQL collation.
                sql.append(" AND (LOCATE(?,LOWER(title))>0 OR LOWER(merchant)=? OR LOWER(category)=?)");
                args.addAll(List.of(term, term, term));
            }
        }
        sql.append(" ORDER BY posted_at DESC, id DESC LIMIT ? OFFSET ?");
        args.add(query.size() + 1);
        args.add(query.page() * query.size());
        var deals = jdbc.query(sql.toString(), (rs, index) -> read(rs), args.toArray());
        var purchases = purchasesFor(deals);
        return deals.stream().map(deal -> withPurchase(deal, purchases)).toList();
    }

    record Feed(String name, String result, LocalDateTime attempt, LocalDateTime success,
                LocalDateTime retry, String stale) {}

    List<Feed> feeds() {
        return jdbc.query("""
                SELECT feed, result, last_attempt_at, last_success_at,
                       CASE WHEN failure_count > 0 THEN next_attempt_at END, stale_sources
                FROM HOTDEAL_SOURCE_STATE ORDER BY feed
                """, (rs, index) -> new Feed(rs.getString(1), rs.getString(2),
                rs.getObject(3, LocalDateTime.class), rs.getObject(4, LocalDateTime.class),
                rs.getObject(5, LocalDateTime.class), rs.getString(6)));
    }

    record Origin(String provider, String source, int added) {}

    List<Origin> origins(LocalDateTime now) {
        var since = now.minusHours(24);
        return jdbc.query("""
                SELECT provider, source_site, COUNT(*) FROM HOTDEAL_ITEM
                WHERE last_seen_at >= ? AND first_seen_at BETWEEN ? AND ?
                GROUP BY provider, source_site ORDER BY provider, COUNT(*) DESC, source_site
                """, (rs, index) -> new Origin(rs.getString(1), rs.getString(2), rs.getInt(3)), since, since, now);
    }

    int gapCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM HOTDEAL_SHEET_GAP", Integer.class);
    }

    boolean digestQueued(LocalDateTime now) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM MATTERMOST_OUTBOX WHERE id=?",
                Integer.class, HotdealDigest.id(now)) > 0;
    }

    List<Item> pending(LocalDateTime now, boolean channel, boolean dm, boolean fallback) {
        var items = jdbc.query("""
                SELECT * FROM HOTDEAL_ITEM
                WHERE ((channel_pending=TRUE AND ? AND first_seen_at >= ?) OR (dm_pending=TRUE AND ? AND posted_at >= ?))
                  AND (is_fallback=FALSE OR ?) AND is_expired=FALSE AND posted_at <= ?
                ORDER BY posted_at DESC, id DESC FOR UPDATE
                """, (rs, index) -> new Item(rs.getLong("id"), read(rs), rs.getBoolean("is_fallback"),
                rs.getBoolean("channel_pending") && channel
                        && !rs.getObject("first_seen_at", LocalDateTime.class).isBefore(now.minusHours(24)),
                rs.getBoolean("dm_pending") && dm && !rs.getObject("posted_at", LocalDateTime.class).isBefore(now.minusHours(1))),
                channel, now.minusHours(24), dm, now.minusHours(1), fallback, now);
        var purchases = purchasesFor(items.stream().map(Item::deal).toList());
        if (purchases.isEmpty()) return items;
        return items.stream().map(i -> new Item(i.id(), withPurchase(i.deal(), purchases),
                i.fallback(), i.channel(), i.dm())).toList();
    }

    // Share a verified destination only for the exact same board post. Different options
    // can share a product_key, so compare the complete normalized URLs, case-sensitively.
    private Map<String, Deal> purchasesFor(List<Deal> deals) {
        var keys = deals.stream().filter(d -> !Deal.UJU.equals(d.provider()) && d.purchaseUrl() == null)
                .map(Deal::postKey).filter(Objects::nonNull).distinct().toList();
        var result = new LinkedHashMap<String, Deal>();
        if (keys.isEmpty()) return result;
        var conflicts = new java.util.HashSet<String>();
        String marks = String.join(",", java.util.Collections.nCopies(keys.size(), "?"));
        jdbc.query("SELECT * FROM HOTDEAL_ITEM WHERE provider='UJU' AND is_expired=FALSE"
                + " AND (purchase_url IS NOT NULL OR product_key IS NOT NULL) AND post_key IN (" + marks + ")", rs -> {
            Deal peer = read(rs);
            String post = rs.getString("post_key");
            if (peer.purchaseUrl() == null || !post.equals(peer.postKey())) {
                conflicts.add(post);
                return;
            }
            Deal prior = result.putIfAbsent(post, peer);
            if (prior != null && (!prior.purchaseUrl().equals(peer.purchaseUrl())
                    || !prior.currency().equals(peer.currency()) || !Objects.equals(prior.price(), peer.price())
                    || !prior.comparableMerchant().equals(peer.comparableMerchant()))) conflicts.add(post);
        }, keys.toArray());
        conflicts.forEach(result::remove);
        return result;
    }

    private static Deal withPurchase(Deal deal, Map<String, Deal> purchases) {
        if (Deal.UJU.equals(deal.provider()) || deal.purchaseUrl() != null) return deal;
        var peer = purchases.get(deal.postKey());
        if (peer == null || !deal.currency().equals(peer.currency())) return deal;
        if (deal.price() != null && peer.price() != null && !deal.price().equals(peer.price())) return deal;
        if (!deal.merchant().isBlank() && !peer.merchant().isBlank()
                && !deal.comparableMerchant().equals(peer.comparableMerchant())) return deal;
        return deal.withPurchase(peer.purchaseUrl());
    }

    // A sheet row may have won the channel slot while the other ledger carries the
    // purchase ID. Only bridge identical board posts with one unambiguous product.
    Map<String, String> verifiedProducts() {
        var result = new LinkedHashMap<String, String>();
        jdbc.query("""
                SELECT post_key, MIN(product_key) FROM HOTDEAL_ITEM
                WHERE post_key IS NOT NULL AND product_key IS NOT NULL AND provider='UJU'
                GROUP BY post_key HAVING COUNT(DISTINCT product_key)=1
                """, rs -> { result.put(rs.getString(1), rs.getString(2)); });
        return result;
    }

    List<Sent> recentlyQueued(LocalDateTime now, List<Item> candidates) {
        // Long-lived identity matches are independent of price. Looser comparisons only use
        // the channel's 24 h / each DM's 2 h history; older rows must not seed title matches.
        var keys = candidates.stream().map(item -> item.deal().postKey()).filter(Objects::nonNull).distinct().toList();
        var args = new ArrayList<Object>(List.of(now.minusHours(2), HotdealDigest.CHANNEL, now.minusHours(24)));
        String exact = "";
        if (!keys.isEmpty()) {
            exact = " OR i.post_key IN (" + String.join(",", java.util.Collections.nCopies(keys.size(), "?")) + ")";
            args.addAll(keys);
        }
        return jdbc.query("""
                SELECT d.channel_id, d.created_at, d.sent_title, d.sent_price, d.sent_currency, d.sent_shipping, d.sent_merchant, i.*
                FROM HOTDEAL_DELIVERY d JOIN HOTDEAL_ITEM i ON i.id=d.item_id
                WHERE d.created_at >= ? OR (d.channel_id=? AND d.created_at >= ?)
                """ + exact, (rs, index) -> {
                    String channel = rs.getString("channel_id");
                    var since = now.minusHours(HotdealDigest.CHANNEL.equals(channel) ? 24 : 2);
                    return new Sent(rs.getLong("id"), channel, sentDeal(rs),
                            rs.getObject("created_at", LocalDateTime.class).isBefore(since));
                }, args.toArray());
    }

    private static Deal read(ResultSet rs) throws SQLException {
        return new Deal(rs.getString("provider"), rs.getString("external_key"), rs.getString("source_site"),
                rs.getString("title"), rs.getString("link"), rs.getString("currency"), rs.getBigDecimal("price_amount"),
                rs.getBigDecimal("shipping_amount"), rs.getString("merchant"), rs.getString("category"),
                rs.getObject("posted_at", LocalDateTime.class), rs.getBoolean("is_expired"), rs.getString("thumbnail_url"),
                rs.getString("origin_url"), rs.getString("product_key"), rs.getString("purchase_url"));
    }

    // Keep the actual sent terms stable when the collector edits the current listing.
    private static Deal sentDeal(ResultSet rs) throws SQLException {
        Deal live = read(rs);
        if (rs.getString("sent_title") == null) return live;
        return new Deal(live.provider(), live.key(), live.source(), rs.getString("sent_title"), live.link(),
                rs.getString("sent_currency"), rs.getBigDecimal("sent_price"), rs.getBigDecimal("sent_shipping"),
                rs.getString("sent_merchant"), live.category(), live.postedAt(), live.expired(),
                live.thumbnail(), live.originUrl(), live.productKey());
    }

    void reserved(Item item, String channel, String outbox, LocalDateTime now) {
        Deal deal = item.deal();
        jdbc.update("""
                INSERT INTO HOTDEAL_DELIVERY(item_id,channel_id,outbox_id,created_at,
                  sent_title,sent_currency,sent_price,sent_shipping,sent_merchant) VALUES (?,?,?,?,?,?,?,?,?)
                """, item.id(), channel, outbox, now, deal.title(), deal.currency(), deal.price(),
                deal.shipping(), deal.merchant());
    }

    void duplicates(List<Duplicate> skipped, LocalDateTime now) {
        if (skipped.isEmpty()) return;
        jdbc.batchUpdate("""
                INSERT INTO HOTDEAL_DUPLICATE(item_id,matched_item_id,target,reason,created_at) VALUES (?,?,?,?,?)
                """, skipped.stream().map(d -> new Object[]{d.id(), d.matched(), d.dm() ? "DM" : "CHANNEL",
                d.reason().name(), now}).toList());
        HotdealEvents.duplicates(skipped);
    }

    void processed(List<Item> items) {
        jdbc.batchUpdate("""
                UPDATE HOTDEAL_ITEM SET channel_pending=(channel_pending AND NOT ?),
                    dm_pending=(dm_pending AND NOT ?) WHERE id=?
                """, items.stream().map(item -> new Object[]{item.channel(), item.dm(), item.id()}).toList());
    }

    // Restrict both housekeeping and channel retention to confirmed, explicitly reserved digests.
    private static final String CONFIRMED = HotdealDigest.FILTER + """
             AND channel_id=? AND post_id IS NOT NULL
             AND EXISTS (SELECT 1 FROM HOTDEAL_DELIVERY d
                         WHERE d.outbox_id=MATTERMOST_OUTBOX.id AND d.channel_id=MATTERMOST_OUTBOX.channel_id)
            """;

    record Post(String id, String postId, String message, LocalDateTime queued) {}

    private static final String DUE = CONFIRMED + """
             AND created_at <= ? AND (state='SENT' OR (state='REMOVING' AND lease_until < CURRENT_TIMESTAMP(6)))
            """;

    int dueCount(LocalDateTime cutoff) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM MATTERMOST_OUTBOX WHERE " + DUE,
                Integer.class, HotdealDigest.CHANNEL, cutoff);
    }

    List<Post> duePosts(LocalDateTime cutoff) {
        return jdbc.query("SELECT id, post_id, message, created_at FROM MATTERMOST_OUTBOX WHERE " + DUE + """
                 ORDER BY CASE WHEN state='SENT' THEN 0 ELSE 1 END, created_at, id LIMIT 6
                """, (rs, index) -> new Post(rs.getString("id"), rs.getString("post_id"),
                rs.getString("message"), rs.getObject("created_at", LocalDateTime.class)), HotdealDigest.CHANNEL, cutoff);
    }

    boolean claimRemoval(Post post) {
        return jdbc.update("""
                UPDATE MATTERMOST_OUTBOX SET state='REMOVING', lease_until=TIMESTAMPADD(MINUTE,5,CURRENT_TIMESTAMP(6))
                WHERE id=? AND post_id=? AND (state='SENT' OR (state='REMOVING' AND lease_until < CURRENT_TIMESTAMP(6)))
                """, post.id(), post.postId()) == 1;
    }

    void finishRemoval(Post post, String state) {
        if (jdbc.update("""
                UPDATE MATTERMOST_OUTBOX SET state=?, lease_until=NULL
                WHERE id=? AND post_id=? AND state='REMOVING'
                """, state, post.id(), post.postId()) != 1) {
            throw new IllegalStateException("Lost hotdeal removal lease");
        }
    }

    void cleanupDigests(LocalDateTime now) {
        jdbc.update("DELETE FROM MATTERMOST_OUTBOX WHERE " + CONFIRMED
                + " AND state IN ('SENT','REMOVED','PROTECTED','MISSING') AND created_at < ?",
                HotdealDigest.CHANNEL, now.minusDays(15));
    }

    void cleanup(LocalDateTime now) {
        jdbc.update("""
                UPDATE HOTDEAL_ITEM SET channel_pending=FALSE WHERE channel_pending=TRUE AND first_seen_at < ?
                """, now.minusHours(24));
        jdbc.update("""
                UPDATE HOTDEAL_ITEM SET dm_pending=FALSE, channel_on_confirmation=FALSE, dm_on_confirmation=FALSE
                WHERE (dm_pending=TRUE OR channel_on_confirmation=TRUE OR dm_on_confirmation=TRUE) AND posted_at < ?
                """, now.minusHours(1));
        jdbc.update("DELETE FROM HOTDEAL_DUPLICATE WHERE created_at < ?", now.minusDays(15));
        jdbc.update("DELETE FROM HOTDEAL_DELIVERY WHERE created_at < ?", now.minusDays(15));
        jdbc.update("DELETE FROM HOTDEAL_ITEM WHERE last_seen_at < ? AND NOT EXISTS " +
                "(SELECT 1 FROM HOTDEAL_DELIVERY d WHERE d.item_id=HOTDEAL_ITEM.id)", now.minusDays(15));
    }
}
