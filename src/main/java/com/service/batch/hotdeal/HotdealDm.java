package com.service.batch.hotdeal;

import com.service.batch.service.webhook.api.vo.MemberEnum;

import java.util.Arrays;
import java.util.Optional;

/** Only the system bot's configured one-to-one conversations can receive subscriptions. */
public final class HotdealDm {
    public static final String PRIMARY = "hotdeal-feed-dm";
    public static final String FALLBACK = "hotdeal-fallback-dm";
    public static final String FILTER = "category IN ('" + PRIMARY + "','" + FALLBACK + "')";

    private HotdealDm() {}

    public static boolean matches(String category) {
        return PRIMARY.equals(category) || FALLBACK.equals(category);
    }

    public static Optional<MemberEnum> recipient(String channel) {
        if (channel == null || !channel.matches("[a-z0-9]{26}") || HotdealDigest.CHANNEL.equals(channel)) {
            return Optional.empty();
        }
        var matched = Arrays.stream(MemberEnum.values())
                .filter(member -> member != MemberEnum.SYSTEM && channel.equals(member.getDirectChannelId()))
                .toList();
        return matched.size() == 1 ? Optional.of(matched.getFirst()) : Optional.empty();
    }
}
