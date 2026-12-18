package com.service.batch.service.market.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.service.batch.service.market.flow.KisHttp.Api;

import java.io.IOException;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** One locked collection run. Only the worker-local token cache survives a new run. */
final class KisSession {
    static final class Tokens {
        private String value = "";
        private Instant expires = Instant.MIN;

        private void accept(JsonNode body, Instant now) {
            String token = body.path("access_token").asText("");
            if (token.isEmpty() || !token.chars().allMatch(c -> c >= 33 && c <= 126))
                throw new IllegalStateException("Invalid KIS access token");
            Instant expiry = now.plusSeconds(Math.min(86400, body.path("expires_in").asLong(86400)));
            String absolute = body.path("access_token_token_expired").asText("");
            if (!absolute.isBlank()) {
                Instant actual = LocalDateTime.parse(absolute, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                        .atZone(ZoneId.of("Asia/Seoul")).toInstant();
                if (actual.isBefore(expiry)) expiry = actual;
            }
            if (!expiry.isAfter(now)) throw new IllegalStateException("KIS returned an expired token");
            value = token;
            expires = expiry.minusSeconds(60);
        }
    }

    interface Sleeper {
        void sleep(long milliseconds) throws InterruptedException;
    }

    private final KisHttp http;
    private final FlowWorkStore work;
    private final KisSettings settings;
    private final Tokens tokens;
    private final Runnable checkOwner;
    private final Clock clock;
    private final Sleeper sleeper;
    private long nextCall = System.nanoTime();

    KisSession(KisHttp http, FlowWorkStore work, KisSettings settings, Tokens tokens,
               Runnable checkOwner, Clock clock, Sleeper sleeper) {
        this.http = http;
        this.work = work;
        this.settings = settings;
        this.tokens = tokens;
        this.checkOwner = checkOwner;
        this.clock = clock;
        this.sleeper = sleeper;
    }

    byte[] master() {
        try {
            for (int attempt = 0; ; attempt++) {
                checkOwner.run();
                try {
                    return http.master();
                } catch (IOException e) {
                    if (attempt == 3) throw new IllegalStateException("KOSPI master download failed");
                    sleeper.sleep(1000L << attempt);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted KOSPI master download");
        }
    }

    JsonNode get(Api api, Map<String, String> params) {
        try {
            return request(api, params);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted KIS collection");
        }
    }

    private JsonNode request(Api api, Map<String,String> params) throws InterruptedException {
        boolean refreshed = false;
        for (int attempt = 0; ; attempt++) {
            if (api != Api.TOKEN && !clock.instant().isBefore(tokens.expires))
                tokens.accept(request(Api.TOKEN, Map.of()), clock.instant());
            long remaining = nextCall - System.nanoTime();
            if (remaining > 0) sleeper.sleep(TimeUnit.NANOSECONDS.toMillis(remaining) + 1);
            checkOwner.run();
            work.reserve(LocalDate.now(clock), settings.dailyBudget);
            nextCall = System.nanoTime() + TimeUnit.SECONDS.toNanos(1) / settings.requestsPerSecond;
            long delay = 1000L << attempt;
            try {
                var reply = http.request(api, params, settings, api == Api.TOKEN ? "" : tokens.value);
                var body = reply.body();
                String code = body == null ? "" : body.path("msg_cd").asText("");
                if (reply.status() == 200 && body != null && (api == Api.TOKEN
                        ? body.hasNonNull("access_token") : "0".equals(body.path("rt_cd").asText()))) return body;
                if (api != Api.TOKEN && !refreshed && attempt < 3
                        && (reply.status() == 401 || "EGW00123".equals(code))) {
                    tokens.expires = Instant.MIN;
                    refreshed = true;
                    continue;
                }
                if (attempt >= 3 || !(Set.of(429,500,502,503,504).contains(reply.status()) || "EGW00201".equals(code)))
                    throw new IllegalStateException("KIS " + api + " HTTP " + reply.status()
                            + (code.matches("[A-Z]{3}[0-9]{5}") ? " " + code : ""));
                if (!reply.retryAfter().isBlank()) {
                    if (!reply.retryAfter().matches("[0-9]{1,3}") || Integer.parseInt(reply.retryAfter()) > 60)
                        throw new IllegalStateException("KIS requested deferred retry " + api);
                    delay = Math.max(delay, Long.parseLong(reply.retryAfter()) * 1000L);
                }
            } catch (IOException e) {
                if (attempt == 3) throw new IllegalStateException("KIS transport or JSON failure " + api);
            }
            sleeper.sleep(delay);
        }
    }
}
