package com.service.batch.utils.enums;

import lombok.AllArgsConstructor;
import lombok.Getter;

@Getter
@AllArgsConstructor
public enum ChannelEnum {

    MATTERMOST_CHANNEL_BOB(6L, "bob", "ao4inqs76jf4bqsw3ukyj84tyw"),
    MATTERMOST_CHANNEL_BOT(7L, "bot", "py5k9sbz1f8udfa5fgj9abcjsw"),


    MATTERMOST_CHANNEL_COIN(0L, "coin", "49te3so5pirzubzrwis4h39uya"),
    MATTERMOST_CHANNEL_NEWS(1L, "news", "7ah4awp48fd9dfqxs87tia4h6c"),
    MATTERMOST_CHANNEL_NEWS_FLASH(2L, "news", "y5g4ki1ypbbezk97rwuwqnpiga"),
    MATTERMOST_CHANNEL_NEWS_MARKETING(3L, "news", "mnkeeidfgbbexf5zkmpthqhzza"),
    MATTERMOST_CHANNEL_NEWS_STOCK(4L, "news", "q3outnqxs3gidxrwzk1y6z7ika"),
    MATTERMOST_CHANNEL_HOTDEAL(5L, "hotdeal", "cmn3hqjawpdn8cwoscock4bmsw");

    private Long id;
    private String key;
    private String value;

    public static ChannelEnum webhookChannel(String key) {
        if (MATTERMOST_CHANNEL_BOB.key.equals(key) || "a".equals(key)) return MATTERMOST_CHANNEL_BOB;
        if (MATTERMOST_CHANNEL_BOT.key.equals(key) || "b".equals(key)) return MATTERMOST_CHANNEL_BOT;
        throw new IllegalArgumentException("Unknown webhook channel");
    }

    // Preserve the existing delivery keys while old and new workers share the database.
    public String deliveryPrefix() {
        return switch (this) {
            case MATTERMOST_CHANNEL_BOB -> "a";
            case MATTERMOST_CHANNEL_BOT -> "b";
            default -> throw new IllegalArgumentException("Not a webhook channel");
        };
    }
}
