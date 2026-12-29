package com.service.batch.hotdeal;

import com.service.batch.utils.enums.ChannelEnum;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

/** Only channel summaries created by this pipeline belong to the retention policy. */
public final class HotdealDigest {
    public static final int INTERVAL_MINUTES = 5;
    static final int MAX_ITEMS = 15;
    public static final String PRIMARY = "hotdeal-digest";
    public static final String FALLBACK = "hotdeal-fallback-digest";
    public static final String CHANNEL = ChannelEnum.MATTERMOST_CHANNEL_HOTDEAL.getValue();
    public static final String FILTER = "category IN ('" + PRIMARY + "','" + FALLBACK + "')";

    private HotdealDigest() {}

    public static boolean matches(String category) {
        return PRIMARY.equals(category) || FALLBACK.equals(category);
    }

    // The shared outbox primary key also guards across nodes, retries and empty/repeated scheduler calls.
    public static String id(LocalDateTime now) {
        return id(now, 0);
    }

    public static String id(LocalDateTime now, int part) {
        var slot = now.truncatedTo(ChronoUnit.MINUTES).minusMinutes(now.getMinute() % INTERVAL_MINUTES);
        String key = "hotdeal-digest:" + CHANNEL + ":" + slot;
        if (part > 0) key += ":" + part;
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
    }
}
