package com.service.batch.hotdeal;

import com.service.batch.utils.MattermostUtil;
import com.service.batch.utils.MattermostUtil.Removal;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

@Service
@RequiredArgsConstructor
public class HotdealRetention {
    private final HotdealSettings settings;
    private final HotdealStore store;
    private final MattermostUtil mattermost;

    public int run() {
        return run(LocalDateTime.now(Deal.SEOUL));
    }

    int run(LocalDateTime now) {
        if (!settings.isEnabled()) return 0;
        var cutoff = now.minusHours(settings.getRetentionHours());
        int due = store.dueCount(cutoff);
        HotdealEvents.retention("DUE", due);
        if (!settings.isRemovePostsEnabled() || due == 0) return 0;

        int removed = 0;
        int failed = 0;
        for (var post : store.duePosts(cutoff)) {
            if (!store.claimRemoval(post)) continue;
            try {
                Removal result = mattermost.removeHotdealDigest(post.postId(), post.message(),
                        millis(post.queued()), millis(cutoff));
                store.finishRemoval(post, result == Removal.TOO_RECENT ? "SENT" : result.name());
                HotdealEvents.retention(result.name(), 1);
                if (result == Removal.REMOVED) removed++;
            } catch (RuntimeException failure) {
                // Leave the short lease in place. The next run always re-reads the thread before a retry.
                HotdealEvents.retention("FAILED", 1);
                failed++;
            }
        }
        if (failed != 0) throw new IllegalStateException("Unconfirmed hotdeal removals: " + failed);
        return removed;
    }

    private static long millis(LocalDateTime value) {
        return value.atZone(Deal.SEOUL).toInstant().toEpochMilli();
    }
}
