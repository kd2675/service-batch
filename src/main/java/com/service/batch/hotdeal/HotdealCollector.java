package com.service.batch.hotdeal;

import com.service.batch.hotdeal.HotdealClient.Reply;
import com.service.batch.hotdeal.HotdealStore.Progress;
import com.service.batch.hotdeal.HotdealStore.Publication;
import com.service.batch.hotdeal.HotdealStore.State;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONException;
import org.springframework.stereotype.Service;
import org.springframework.web.util.UriUtils;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

import static com.service.batch.hotdeal.Deal.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class HotdealCollector {
    static final URI SHEET_API = URI.create("https://hotdealsheet.com/api/deals");
    static final URI SHEET_STATUS = URI.create("https://hotdealsheet.com/status.json");
    static final URI SHEET_RSS = URI.create("https://hotdealsheet.com/rss.xml");
    static final URI UJU_API = URI.create("https://ujudeal.com/api/ai/prices.json");
    static final URI UJU_SITE = URI.create("https://ujudeal.com/site");
    static final URI UJU_RSS = URI.create("https://ujudeal.com/deals/rss.xml");
    private static final int MAX_PAGES = 3;
    private final HotdealSettings settings;
    private final HotdealStore store;
    private final HotdealClient client;

    public int collect() throws InterruptedException {
        if (!settings.isEnabled()) return 0;
        return collect(LocalDateTime.now(SEOUL));
    }

    int collect(LocalDateTime now) throws InterruptedException {
        // Host-wide denial takes precedence over switching from JSON to RSS.
        State sheet = store.state(SHEET);
        State status = store.state("STATUS");
        State rss = store.state("SHEET_RSS");
        State detail = store.state("DETAIL");
        State pageState = store.state("SHEET_PAGE");
        boolean blocked = restricted(now, sheet, status, rss, detail, pageState);
        boolean seeded = sheet.success() != null;
        Result primary = blocked ? Result.DOWN : pages(sheet, pageState, detail, now);
        int count = primary.count();
        boolean available = primary.ok();
        Set<String> stale = status.success() != null && status.success().isAfter(now.minusHours(1))
                ? status.stale() : Set.of();
        if (primary.ok() && !primary.restricted() && status.due(now)) {
            client.spaceRequests();
            Result health = poll("STATUS", status, now, 30, false, false,
                    previous -> health(now));
            if (health.ok()) stale = health.stale();
        } else if (!primary.ok() && !blocked && !primary.restricted() && rss.due(now)) {
            client.spaceRequests();
            Result backup = poll("SHEET_RSS", rss, now, 60, true, seeded || rss.success() != null,
                    previous -> rss(SHEET, client.get(SHEET_RSS, previous.etag())));
            count += backup.count();
            available = backup.ok();
        }

        // An accessible list may still be a cached copy from before a total upstream outage.
        boolean primaryHealthy = primary.ok() && stale.size() < DealSource.values().length;
        if (primary.ok() && !primaryHealthy) available = false;
        if (settings.isUjuEnabled()) {
            State uju = store.state(UJU);
            State ujuRss = store.state("UJU_RSS");
            State images = store.state("UJU_IMAGES");
            if (!restricted(now, uju, ujuRss) && !("THROTTLED".equals(images.result()) && !images.due(now))) {
                // Observe the first baseline silently. New UJU offers also qualify alongside a healthy sheet.
                boolean announce = seeded || uju.success() != null;
                Result prices = poll(UJU, uju, now, 5, true, announce, previous -> {
                    Reply response = checked(client.get(UJU_API, null));
                    var items = DealParser.uju(response.text());
                    if ((settings.isUjuOriginsEnabled() || settings.isThumbnailsEnabled()) && images.due(now)) {
                        items = enrichCards(items, images, now);
                    }
                    return Batch.items(items, null);
                });
                available |= prices.ok();
                count += prices.count();
                if (!prices.ok() && !prices.restricted() && ujuRss.due(now)) {
                    client.spaceRequests();
                    Result backup = poll("UJU_RSS", ujuRss, now, 10, true, announce || ujuRss.success() != null,
                            previous -> rss(UJU, client.get(UJU_RSS, previous.etag())));
                    available |= backup.ok();
                    count += backup.count();
                }
            }
        }

        for (DealSource site : settings.getDirectSources()) {
            if (primary.ok() && !stale.contains(site.name())) continue;
            State state = store.state(site.name());
            Result result = poll(site.name(), state, now, 10, true, seeded || state.success() != null,
                    previous -> {
                        Reply response = client.direct(site, previous.etag());
                        if (site.rss || response.syndicated()) return rss(site.name(), response);
                        if (response.status() == 304) return Batch.unchanged(response);
                        return Batch.items(DealParser.board(site, checked(response).body()), response.etag());
                    });
            available |= result.ok();
            count += result.count();
        }
        if (!available) throw new IllegalStateException("No hotdeal feed available. Check HOTDEAL_SOURCE_STATE");
        log.info("Hotdeal cycle completed primary={} stale={} observations={}", primaryHealthy, stale, count);
        return count;
    }

    private List<Deal> enrichCards(List<Deal> items, State previous, LocalDateTime now) throws InterruptedException {
        client.spaceRequests();
        try {
            var cards = UjuCards.parse(checked(client.get(UJU_SITE, null)).text());
            var enriched = items.stream().map(item -> cards.enrich(item, settings.isUjuOriginsEnabled(),
                    settings.isThumbnailsEnabled())).toList();
            store.record("UJU_IMAGES", now, new State("OK", 0, now, nextPoll(now, 5), null, Set.of()));
            return enriched;
        } catch (IOException | IllegalArgumentException invalid) {
            store.record("UJU_IMAGES", now, failure("UJU_IMAGES", previous, now, invalid));
            return items;
        }
    }

    // Success follows the scheduler's minute boundary. Retry-After always uses the exact response time.
    private static LocalDateTime nextPoll(LocalDateTime now, int minutes) {
        return now.truncatedTo(ChronoUnit.MINUTES).plusMinutes(minutes);
    }

    private Result pages(State previous, State pageState, State detail, LocalDateTime now) throws InterruptedException {
        if (!previous.due(now)) return cached(previous, now);
        boolean seeded = previous.success() != null;
        var all = new LinkedHashMap<String, Deal>();
        var gaps = new ArrayDeque<>(store.gaps());
        var visited = new HashSet<String>();
        var known = new HashSet<String>();
        State pageAttempt = null;
        // Always visit the head. Rotate outstanding cursors so an older gap cannot
        // be starved by new arrivals. Only consume a cursor after a valid response.
        for (int page = 0; page < MAX_PAGES; page++) {
            if (page > 0 && (gaps.isEmpty() || !pageState.due(now))) break;
            try {
                URI url = SHEET_API;
                if (page > 0) {
                    String cursor = gaps.getFirst();
                    if (!visited.add(cursor)) throw new IllegalArgumentException("Repeated sheet cursor");
                    client.spaceRequests();
                    url = URI.create(SHEET_API + "?cursor=" + UriUtils.encode(cursor, StandardCharsets.UTF_8));
                }
                var result = DealParser.sheet(checked(client.get(url, null)).text());
                var valid = validDates(SHEET, result.deals(), now);
                for (var item : valid) all.putIfAbsent(item.key(), item);
                if (!seeded) break;
                // A retry must not mistake rows written by the incomplete scan for its old boundary.
                var overlap = store.knownKeys(valid, page == 0 ? now : previous.success());
                known.addAll(overlap);
                if (page > 0) {
                    gaps.removeFirst();
                    pageAttempt = new State("OK", 0, now, null, null, Set.of());
                }
                String next = result.cursor();
                if (overlap.isEmpty() && !next.isBlank() && !gaps.contains(next)) gaps.addLast(next);
            } catch (IOException | IllegalArgumentException | DateTimeException | JSONException invalid) {
                if (page == 0) {
                    State error = failure(SHEET, previous, now, invalid);
                    store.record(SHEET, now, error);
                    return new Result(false, error.restricted(now), 0, Set.of());
                }
                pageAttempt = failure("SHEET_PAGE", pageState, now, invalid);
                gaps.addLast(gaps.removeFirst());
                break;
            }
        }
        var deals = new ArrayList<>(all.values());
        boolean limited = pageAttempt != null && pageAttempt.restricted(now);
        if (seeded && (pageAttempt == null || pageAttempt.failures() == 0)
                && settings.getDetailLimit() > 0 && detail.due(now)) {
            limited = enrich(deals, known, detail, now);
        }
        State state = new State(gaps.isEmpty() ? "OK" : "PARTIAL", 0,
                gaps.isEmpty() ? now : previous.success(), nextPoll(now, 5), null, Set.of());
        store.snapshot(SHEET, deals, now, state, publication(SHEET, false, seeded),
                new Progress(List.copyOf(gaps), pageAttempt));
        log.info("Hotdeal feed=SHEET result={} observations={} remainingCursors={}", state.result(), deals.size(), gaps.size());
        return new Result(true, limited, deals.size(), Set.of());
    }

    private boolean enrich(List<Deal> deals, Set<String> known, State previous, LocalDateTime now) throws InterruptedException {
        int remaining = settings.getDetailLimit();
        for (int i = 0; i < deals.size() && remaining > 0; i++) {
            Deal deal = deals.get(i);
            if (!deal.fresh(now) || !known.add(deal.key())) continue;
            remaining--;
            client.spaceRequests();
            URI detail = URI.create(SHEET_API + "/" + UriUtils.encode(deal.key(), StandardCharsets.UTF_8));
            try {
                deals.set(i, DealParser.detail(deal, checked(client.get(detail, null)).text()));
            } catch (IOException | JSONException | IllegalArgumentException | DateTimeException invalid) {
                State error = failure("DETAIL", previous, now, invalid);
                store.record("DETAIL", now, error);
                return error.restricted(now);
            }
        }
        if (remaining < settings.getDetailLimit()) {
            store.record("DETAIL", now, new State("OK", 0, now, null, null, Set.of()));
        }
        return false;
    }

    private Batch health(LocalDateTime now) throws IOException {
        Reply reply = client.get(SHEET_STATUS, null);
        if (reply.status() != 503 || reply.retryAfter() != null) checked(reply);
        var status = DealParser.status(reply.text(), now);
        if ((!status.ok() || reply.status() == 503) && status.stale().isEmpty()) {
            throw new IllegalArgumentException("Unspecified status degradation");
        }
        return new Batch(List.of(), null, status.stale(), false);
    }

    private static Batch rss(String provider, Reply reply) throws IOException {
        if (reply.status() == 304) return Batch.unchanged(reply);
        return Batch.items(DealParser.rss(provider, checked(reply).body()), reply.etag());
    }

    private static Reply checked(Reply reply) throws FailedRequest {
        if (reply.status() != 200) throw new FailedRequest(reply);
        return reply;
    }

    private static boolean restricted(LocalDateTime now, State... states) {
        for (State state : states) if (state.restricted(now)) return true;
        return false;
    }

    private static Result cached(State previous, LocalDateTime now) {
        return new Result(previous.failures() == 0 && previous.success() != null,
                previous.restricted(now), 0, previous.stale());
    }

    private static List<Deal> validDates(String feed, List<Deal> items, LocalDateTime now) {
        var valid = items.stream().filter(item -> !item.postedAt().isAfter(now.plusMinutes(2))
                && item.postedAt().isAfter(now.minusDays(7))).toList();
        if (valid.isEmpty()) throw new IllegalArgumentException("Invalid feed dates");
        if (valid.size() < items.size()) log.info("Hotdeal feed={} invalidDates={}", feed, items.size() - valid.size());
        return valid;
    }

    private Publication publication(String feed, boolean fallback, boolean seeded) {
        boolean wait = "SHEET_RSS".equals(feed) && !settings.isPublishFallback();
        boolean eligible = seeded && (!fallback || settings.isPublishFallback() || wait);
        return new Publication(fallback, wait, eligible && settings.canPublish(false), eligible && settings.canPublish(true));
    }

    private static State failure(String feed, State previous, LocalDateTime now, Exception invalid) {
        Reply reply = invalid instanceof FailedRequest request ? request.reply : null;
        int status = reply == null ? 0 : reply.status();
        String retry = reply == null ? null : reply.retryAfter();
        int failures = Math.min(10, previous.failures() + 1);
        boolean policy = invalid instanceof HotdealClient.PolicyDenied;
        boolean denied = policy || status == 401 || status == 403 || status == 451;
        boolean throttle = status == 429 || retry != null;
        String reason = policy ? "POLICY_DENIED" : denied ? "DENIED" : throttle ? "THROTTLED" : status > 0 ? "HTTP_" + status
                : invalid instanceof IOException ? "NETWORK" : "INVALID_FEED";
        // Relative Retry-After is measured from this response, not from the first request in the cycle.
        var base = reply != null && reply.receivedAt() != null && reply.receivedAt().isAfter(now) ? reply.receivedAt() : now;
        LocalDateTime next = denied ? null : retryAt(base, failures, throttle, retry);
        log.warn("Hotdeal feed={} result={} http={} attempts={} next={}", feed, reason, status, failures, next);
        return new State(reason, failures, previous.success(), next, previous.etag(), previous.stale());
    }

    private Result poll(String feed, State previous, LocalDateTime now, int minutes, boolean fallback,
                        boolean seeded, Fetch fetch) throws InterruptedException {
        if (!previous.due(now)) return cached(previous, now);
        Batch batch;
        try {
            batch = fetch.read(previous);
            if (batch.unchanged() && previous.etag() == null) throw new IllegalArgumentException("Unexpected 304");
            if (!batch.items().isEmpty()) batch = Batch.items(validDates(feed, batch.items(), now), batch.etag());
        } catch (IOException | IllegalArgumentException | DateTimeException | JSONException invalid) {
            State error = failure(feed, previous, now, invalid);
            store.record(feed, now, error);
            return new Result(false, error.restricted(now), 0, previous.stale());
        }

        String etag = batch.unchanged() ? previous.etag() : batch.etag();
        String result = batch.unchanged() ? "UNCHANGED" : batch.stale().isEmpty() ? "OK" : "STALE";
        State state = new State(result, 0, now, nextPoll(now, minutes),
                etag != null && etag.length() <= 512 ? etag : null, batch.stale());
        Publication publication = publication(feed, fallback, seeded);
        store.snapshot(feed, batch.items(), now, state, publication, null);
        log.info("Hotdeal feed={} result={} observations={} eligible={} waitForJson={}", feed, result, batch.items().size(),
                publication.channel() || publication.dm(), publication.waitForJson());
        return new Result(true, false, batch.items().size(), batch.stale());
    }

    static LocalDateTime retryAt(LocalDateTime now, int failures, boolean throttled, String retry) {
        var next = now.plusMinutes(Math.max(throttled ? 60 : 10, Math.min(360, 10L << (failures - 1))));
        if (retry == null) return next;
        try {
            var requested = retry.matches("[0-9]+") ? now.plusSeconds(Long.parseLong(retry))
                    : ZonedDateTime.parse(retry, DateTimeFormatter.RFC_1123_DATE_TIME)
                    .withZoneSameInstant(SEOUL).toLocalDateTime();
            return requested.isAfter(next) ? requested : next;
        } catch (DateTimeException | NumberFormatException | ArithmeticException invalidHeader) {
            return next;
        }
    }

    private record Batch(List<Deal> items, String etag, Set<String> stale, boolean unchanged) {
        static Batch items(List<Deal> items, String etag) { return new Batch(items, etag, Set.of(), false); }
        static Batch unchanged(Reply reply) { return new Batch(List.of(), reply.etag(), Set.of(), true); }
    }

    private record Result(boolean ok, boolean restricted, int count, Set<String> stale) {
        static final Result DOWN = new Result(false, true, 0, Set.of());
    }

    private interface Fetch {
        Batch read(State previous) throws IOException, InterruptedException;
    }

    private static class FailedRequest extends IOException {
        private final Reply reply;

        FailedRequest(Reply reply) {
            this.reply = reply;
        }
    }
}
