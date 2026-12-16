package com.service.batch.service.market;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Pattern;

@Slf4j
final class MarketText {
    static final String UNAVAILABLE = "확인 불가";
    static final String SOURCE = "네이버 증권 · 한국시간 기준 · 시세 지연 가능";
    static final DateTimeFormatter KST = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .withZone(ZoneId.of("Asia/Seoul"));

    private static final Pattern GROUPED = Pattern.compile("[+-]?[0-9]{1,3}(?:,[0-9]{3})+(?:[.][0-9]+)?");

    private MarketText() {}

    static String time(JsonNode row) {
        Instant timestamp = OffsetDateTime.parse(row.path("localTradedAt").asText()).toInstant();
        return KST.format(timestamp) + (stale(row) ? " (갱신 지연)" : "");
    }

    static boolean stale(JsonNode row) {
        Instant timestamp = OffsetDateTime.parse(row.path("localTradedAt").asText()).toInstant();
        return stale(timestamp, "OPEN".equals(row.path("marketStatus").asText()));
    }

    static boolean stale(Instant timestamp, boolean open) {
        Duration age = Duration.between(timestamp, Instant.now());
        return age.compareTo(Duration.ofMinutes(-5)) < 0
                || age.compareTo(open ? Duration.ofMinutes(30) : Duration.ofHours(24)) > 0;
    }

    static BigDecimal number(JsonNode row, String key) {
        String raw = row.path(key).asText();
        if (raw.contains(",") && !GROUPED.matcher(raw).matches()) throw new NumberFormatException(key);
        return new BigDecimal(raw.replace(",", ""));
    }

    static BigDecimal price(JsonNode row) {
        BigDecimal value = number(row, "closePrice");
        if (value.signum() <= 0) throw new IllegalArgumentException("Invalid price");
        return value;
    }

    static String change(JsonNode row) {
        return String.format(Locale.US, "%+.2f%%", number(row, "fluctuationsRatio"));
    }

    static String money(BigDecimal value, String unit) {
        int decimals = Math.min(6, Math.max("원".equals(unit) ? 0 : 2, value.stripTrailingZeros().scale()));
        return String.format(Locale.US, "%,." + decimals + "f", value) + unit;
    }

    static CompletableFuture<String> part(String label, Supplier<String> task) {
        var result = new CompletableFuture<String>();
        Thread worker = Thread.startVirtualThread(() -> {
            try {
                result.complete(task.get());
            } catch (RuntimeException ex) {
                result.completeExceptionally(ex);
            }
        });
        return result.orTimeout(3, TimeUnit.SECONDS).exceptionally(error -> {
            worker.interrupt();
            log.warn("{} 조회 실패 ({})", label, error.getClass().getSimpleName());
            return label + " " + UNAVAILABLE;
        });
    }
}
