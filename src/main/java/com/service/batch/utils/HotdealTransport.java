package com.service.batch.utils;

import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.util.Timeout;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;

/** A failed POST needs review and every DELETE needs a fresh thread check. Never retry below those checks. */
@Component
final class HotdealTransport implements AutoCloseable {
    private final CloseableHttpClient client;
    final RestTemplate http;

    HotdealTransport() {
        client = HttpClients.custom().disableAutomaticRetries().disableRedirectHandling().disableCookieManagement()
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setConnectionRequestTimeout(Timeout.ofSeconds(3))
                        .setResponseTimeout(Timeout.ofSeconds(10)).build())
                .build();
        var factory = new HttpComponentsClientHttpRequestFactory(client);
        factory.setConnectTimeout(3000);
        http = new RestTemplate(factory);
    }

    @Override
    public void close() throws IOException {
        client.close();
    }
}
