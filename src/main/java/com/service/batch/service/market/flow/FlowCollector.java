package com.service.batch.service.market.flow;

import com.service.batch.database.batch.MySqlNamedLock;
import com.service.batch.service.market.flow.FlowWorkStore.Plan;
import com.service.batch.service.market.flow.FlowWorkStore.Target;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.stream.Collectors;

@Service
@Slf4j
@RequiredArgsConstructor
public class FlowCollector {
    public static final String JOB = "importStockFlow";
    private final FlowStore store;
    private final FlowWorkStore work;
    private final KisSettings settings;
    private final KisHttp http;
    private final MySqlNamedLock lock;
    private final KisSession.Tokens tokens = new KisSession.Tokens();

    public void collect() {
        if (!settings.configured()) throw new IllegalStateException("KIS credentials not configured");
        try {
            boolean acquired = lock.runChecked("service-batch:stock-flow",
                    check -> run(Clock.system(ZoneId.of("Asia/Seoul")), Thread::sleep, check));
            if (!acquired) log.info("Stock flow collection already running");
        } catch (Exception e) {
            throw new IllegalStateException("Stock flow collection failed", e);
        }
    }

    void run(Clock clock, KisSession.Sleeper sleeper, Runnable check) {
        var now = ZonedDateTime.now(clock);
        LocalDate today = now.toLocalDate();
        LocalDate through = now.getHour() >= 20 ? today : today.minusDays(1);
        var existing = store.days();
        if (existing.stream().anyMatch(day -> !KisSettings.SOURCE.equals(day.source())))
            throw new IllegalStateException("Existing stock flow history is from another provider");
        var published = existing.stream().collect(Collectors.toMap(FlowStore.Day::date, d -> d));
        var plans = work.plans(through);
        boolean discover = through.equals(today) && !published.containsKey(today)
                && plans.stream().noneMatch(p -> p.day().equals(today));
        if (!discover && plans.isEmpty()) return;

        var market = new KisMarket(new KisSession(http, work, settings, tokens, check, clock, sleeper));
        var index = market.calendar(plans.isEmpty() ? through : plans.getFirst().day(), through);
        if (discover && index.containsKey(today)) {
            var members = market.members(today);
            check.run();
            if (!today.equals(LocalDate.now(clock))) throw new IllegalStateException("KST day changed during lookup");
            work.prepare(today, 1, members);
            plans = work.plans(through);
        }
        if (plans.isEmpty()) {
            log.info("No KOSPI session available for {}", today);
            return;
        }

        verifyCalendar(plans, existing, index);
        var pending = new TreeMap<String, List<Target>>();
        for (Plan plan : plans) {
            var old = published.get(plan.day());
            if (old != null && plan.revision() <= old.revision())
                throw new IllegalStateException("Correction requires a newer revision " + plan.day());
            check.run();
            for (var target : work.pending(plan, index.lowerKey(plan.day()), index.get(plan.day())))
                pending.computeIfAbsent(target.code(), ignored -> new ArrayList<>()).add(target);
        }

        log.info("Stock flow collecting sessions={} pendingStocks={}", plans.size(), pending.size());
        for (var targets : pending.values()) {
            var stocks = market.collect(targets);
            check.run();
            stocks.forEach(work::checkpoint);
        }

        // Extend an existing calendar from the nearest boundary, never over a missing session.
        LocalDate oldest = existing.isEmpty() ? LocalDate.MIN : existing.getLast().date();
        var bound = new TreeMap<LocalDate, Plan>();
        work.plans(through).forEach(p -> bound.put(p.day(), p));
        if (plans.size() != bound.size() || plans.stream().anyMatch(p -> !bound.containsKey(p.day())
                || bound.get(p.day()).revision() != p.revision() || bound.get(p.day()).hash() == null))
            throw new IllegalStateException("Stock flow plans changed during collection");
        var order = new ArrayList<>(bound.tailMap(oldest, true).values());
        order.addAll(bound.headMap(oldest, false).descendingMap().values());
        for (Plan plan : order) {
            check.run();
            work.publish(plan, today);
            log.info("Stock flow published date={} revision={} stocks={}", plan.day(), plan.revision(), plan.count());
        }
    }

    // Fail before using the daily request budget on thousands of unpublishable rows.
    private static void verifyCalendar(List<Plan> plans, List<FlowStore.Day> existing,
                                       NavigableMap<LocalDate, ?> index) {
        var dates = new TreeMap<LocalDate, LocalDate>();
        for (var day : existing) dates.put(day.date(), day.previous());
        for (Plan plan : plans) {
            LocalDate previous = index.lowerKey(plan.day());
            if (!index.containsKey(plan.day()) || previous == null)
                throw new IllegalStateException("Missing KOSPI date " + plan.day());
            LocalDate known = dates.put(plan.day(), previous);
            if (known != null && !previous.equals(known))
                throw new IllegalStateException("Changed KOSPI calendar " + plan.day());
        }
        LocalDate last = null;
        for (var entry : dates.entrySet()) {
            if (last != null && !last.equals(entry.getValue()))
                throw new IllegalStateException("Missing stock flow universe for " + entry.getValue());
            last = entry.getKey();
        }
    }
}
