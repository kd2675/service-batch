package com.service.batch.hotdeal;

import crawlercommons.robots.SimpleRobotRules;
import crawlercommons.robots.SimpleRobotRulesParser;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.util.Timeout;
import org.jsoup.Jsoup;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class HotdealClient implements AutoCloseable {
    static final String AGENT = "SecondHotdeal";
    static final class PolicyDenied extends IOException {}
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private record BoardPolicy(SimpleRobotRules rules, Instant until, URI rss) {}
    private final Map<DealSource, BoardPolicy> policies = new ConcurrentHashMap<>();
    private final CloseableHttpClient http = HttpClients.custom()
            .disableAutomaticRetries().disableRedirectHandling().disableCookieManagement()
            .setUserAgent(AGENT + "/1.0")
            .setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create()
                    .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(Timeout.ofSeconds(3)).build())
                    .build())
            .setDefaultRequestConfig(RequestConfig.custom().setResponseTimeout(Timeout.ofSeconds(6))
                    .setConnectionRequestTimeout(Timeout.ofSeconds(2)).build())
            .build();

    public record Reply(int status, byte[] body, String retryAfter, String etag, boolean syndicated, LocalDateTime receivedAt) {
        public Reply(int status, byte[] body, String retryAfter, String etag) {
            this(status, body, retryAfter, etag, false, null);
        }

        public Reply(int status, byte[] body, String retryAfter, String etag, boolean syndicated) {
            this(status, body, retryAfter, etag, syndicated, null);
        }

        String text() {
            return new String(body, java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    public Reply get(URI url, String etag) throws IOException {
        HttpGet request = new HttpGet(url);
        if (etag != null && !etag.isBlank()) request.setHeader("If-None-Match", etag);
        return http.execute(request, response -> {
            int code = response.getCode();
            byte[] body = new byte[0];
            if ((code == 200 || code == 503) && response.getEntity() != null) {
                body = response.getEntity().getContent().readNBytes(MAX_BYTES + 1);
                if (body.length > MAX_BYTES) throw new IOException("Feed exceeds 2 MiB");
            }
            return new Reply(code, body, header(response, "Retry-After"), header(response, "ETag"),
                    false, LocalDateTime.now(Deal.SEOUL));
        });
    }

    void spaceRequests() throws InterruptedException {
        Thread.sleep(1100);
    }

    Reply direct(DealSource source, String etag) throws IOException, InterruptedException {
        BoardPolicy cached = policies.get(source);
        if (cached == null || !Instant.now().isBefore(cached.until())) {
            URI url = source.feed.resolve("/robots.txt");
            Reply policy = get(url, null);
            if (policy.status() != 200) return policy;
            if (policy.text().stripLeading().startsWith("<") || !policy.text().toLowerCase(java.util.Locale.ROOT).contains("user-agent:")) {
                throw new PolicyDenied();
            }
            SimpleRobotRules rules = new SimpleRobotRulesParser().parseContent(
                    url.toString(), policy.body(), "text/plain", List.of(AGENT.toLowerCase(java.util.Locale.ROOT)));
            if (!rules.isAllowed(source.feed.toString()) || rules.getCrawlDelay() > 5000) {
                throw new PolicyDenied();
            }
            Thread.sleep(Math.max(1000L, rules.getCrawlDelay()));
            cached = new BoardPolicy(rules, Instant.now().plusSeconds(6 * 3600), null);
            policies.put(source, cached);
        }
        if (source.rss) return get(source.feed, etag);
        URI rss = cached.rss();
        if (rss == null) {
            Reply page = get(source.feed, null);
            if (page.status() != 200) return page;
            var header = Jsoup.parse(new ByteArrayInputStream(page.body()), null, source.feed.toString()).head();
            var link = header.selectFirst("link[rel=alternate][type=application/rss+xml][href]");
            if (link == null) return page;
            rss = source.feed.resolve(link.attr("href"));
            if (!source.recognizesFeed(rss) || !cached.rules().isAllowed(rss.toString())) {
                throw new PolicyDenied();
            }
            Thread.sleep(Math.max(1000L, cached.rules().getCrawlDelay()));
            policies.put(source, new BoardPolicy(cached.rules(), cached.until(), rss));
            etag = null;
        }
        Reply reply = get(rss, etag);
        return new Reply(reply.status(), reply.body(), reply.retryAfter(), reply.etag(), true, reply.receivedAt());
    }

    private static String header(ClassicHttpResponse response, String name) {
        var header = response.getFirstHeader(name);
        return header == null ? null : header.getValue();
    }

    @Override
    public void close() throws IOException {
        http.close();
    }
}
