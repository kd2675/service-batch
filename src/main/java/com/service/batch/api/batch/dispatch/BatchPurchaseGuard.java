package com.service.batch.api.batch.dispatch;

import com.service.batch.api.batch.biz.BatchRequestConflictException;
import com.service.batch.api.batch.dispatch.BatchDispatchStore.Kind;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.WeekFields;

import static com.service.batch.api.batch.dispatch.BatchDispatchStore.State.REVIEW;
import static com.service.batch.api.batch.dispatch.BatchDispatchStore.State.SUCCEEDED;

@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "batch.dispatch.enabled", havingValue = "true")
public class BatchPurchaseGuard {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private final BatchDispatchStore store;

    public static boolean isPurchase(String jobType) {
        return "buy".equals(jobType) || "buyPension".equals(jobType);
    }

    public void execute(String jobType, Runnable purchase) {
        LocalDate today = LocalDate.now(SEOUL);
        var week = WeekFields.ISO;
        String key = today.get(week.weekBasedYear()) + "-W" + today.get(week.weekOfWeekBasedYear());
        var run = store.accept(Kind.PURCHASE, jobType, key, "{}");
        if (run.state() == SUCCEEDED) {
            return;
        }
        var claimed = store.claim(run.id(), 900);
        if (claimed.isEmpty()) {
            if (store.find(run.id()).orElseThrow().state() == SUCCEEDED) {
                return;
            }
            throw new BatchRequestConflictException("Purchase is already running or needs receipt reconciliation");
        }
        var claim = claimed.get();
        try {
            purchase.run();
        } catch (RuntimeException failure) {
            try {
                store.finish(claim, REVIEW);
            } catch (RuntimeException updateError) {
                failure.addSuppressed(updateError);
            }
            throw failure;
        }
        store.finish(claim, SUCCEEDED);
    }
}
