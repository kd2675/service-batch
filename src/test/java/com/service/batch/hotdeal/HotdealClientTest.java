package com.service.batch.hotdeal;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.service.batch.hotdeal.HotdealPipelineTest.response;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HotdealClientTest {
    private static final DealSource SITE = DealSource.DAMOANG;
    private static final URI POLICY = SITE.feed.resolve("/robots.txt");
    private static final URI RSS = SITE.feed.resolve("/economy/rss");

    @Test
    void robotsRestrictionStopsBeforeTheBoard() throws Exception {
        try (var client = new LocalClient(Map.of(POLICY, response(200, "User-agent: *\nDisallow: /economy\n")))) {
            assertThatThrownBy(() -> client.direct(SITE, null)).isInstanceOf(HotdealClient.PolicyDenied.class);
            assertThat(client.requests).containsExactly(POLICY);
        }
    }

    @Test
    void followsOnlyAnAdvertisedFirstPartyFeedAndDoesNotReadHtmlAfterDenial() throws Exception {
        String html = """
                <html><head><link rel="alternate" type="application/rss+xml" href="/economy/rss"></head></html>
                """;
        try (var client = new LocalClient(Map.of(POLICY, response(200, "User-agent: *\nAllow: /\n"),
                SITE.feed, response(200, html), RSS, response(403, "")))) {
            var reply = client.direct(SITE, null);
            assertThat(reply.syndicated()).isTrue();
            assertThat(reply.status()).isEqualTo(403);
            assertThat(client.requests).containsExactly(POLICY, SITE.feed, RSS);
        }
    }

    @Test
    void rejectsUnknownHostsBoardsPortsAndPrivatePaths() {
        assertThat(SITE.recognizesFeed(RSS)).isTrue();
        for (String url : List.of("https://damoang.net@evil.test/economy/rss", "https://damoang.net:8000/economy/rss",
                "https://damoang.net/admin/rss", "https://damoang.net/bbs/rss.php?bo_table=private",
                "http://damoang.net/economy/rss", "https://damoang.net/economy/rss?next=evil")) {
            assertThat(SITE.recognizesFeed(URI.create(url))).as(url).isFalse();
        }
    }

    private static class LocalClient extends HotdealClient {
        private final List<URI> requests = new ArrayList<>();
        private final Map<URI, Reply> responses;

        LocalClient(Map<URI, Reply> responses) {
            this.responses = responses;
        }

        @Override
        public Reply get(URI url, String etag) {
            requests.add(url);
            if (!responses.containsKey(url)) throw new AssertionError("Unexpected request");
            return responses.get(url);
        }
    }
}
