package com.service.batch.utils;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import java.net.URI;

@Component
class MattermostConfigurationHealth implements HealthIndicator {
    private final boolean configured;

    MattermostConfigurationHealth(Environment environment,
            @Value("${mattermost.base-url}") String baseUrl,
            @Value("${mattermost.system-bot-token}") String token,
            @Value("${batch.dispatch.enabled:false}") boolean dispatch) {
        boolean required = dispatch || environment.acceptsProfiles(Profiles.of("prod", "prod-backup"));
        URI address = URI.create(baseUrl);
        configured = !token.isBlank() && address.getHost() != null && address.getUserInfo() == null
                && address.getQuery() == null && address.getFragment() == null
                && ("http".equals(address.getScheme()) || "https".equals(address.getScheme()));
        if (required && !configured) {
            throw new IllegalStateException("Check MATTERMOST_BASE_URL and MATTERMOST_SYSTEM_BOT_TOKEN before startup");
        }
    }

    @Override
    public Health health() {
        return (configured ? Health.up() : Health.unknown()).withDetail("configured", configured).build();
    }
}
