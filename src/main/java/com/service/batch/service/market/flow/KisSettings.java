package com.service.batch.service.market.flow;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
final class KisSettings {
    static final String SOURCE = "kis";
    final String appKey;
    final String secret;
    final int dailyBudget;
    final int requestsPerSecond;

    KisSettings(@Value("${kis.appkey:}") String appKey,
                @Value("${kis.appsecret:}") String secret,
                @Value("${stock.flow.daily.budget:2500}") int dailyBudget,
                @Value("${stock.flow.requests.per.second:2}") int requestsPerSecond) {
        if (appKey.isBlank() != secret.isBlank() || !valid(appKey) || !valid(secret))
            throw new IllegalArgumentException("Check KIS_APPKEY and KIS_APPSECRET");
        if (dailyBudget < 1 || requestsPerSecond < 1 || requestsPerSecond > 18)
            throw new IllegalArgumentException("Check STOCK_FLOW_DAILY_BUDGET and STOCK_FLOW_REQUESTS_PER_SECOND");
        this.appKey = appKey;
        this.secret = secret;
        this.dailyBudget = dailyBudget;
        this.requestsPerSecond = requestsPerSecond;
    }

    private static boolean valid(String key) {
        return key.chars().allMatch(c -> c >= 33 && c <= 126);
    }

    boolean configured() {
        return !appKey.isEmpty();
    }
}
