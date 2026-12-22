package com.service.batch.service.news.search;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClientException;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecentNewsSearchClientTest {
    @Test
    void waitsForASlowSearchResponseAndReportsUnavailable() throws Exception {
        HttpServer api = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        api.createContext("/api/news/search", request -> {
            try (request) {
                String body = new String(request.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (!request.getRequestURI().getPath().equals("/api/news/search")
                        || !body.contains("미국이 중국에") || !request.getRequestMethod().equals("POST")) {
                    request.sendResponseHeaders(503, -1);
                    return;
                }
                Thread.sleep(Duration.ofSeconds(6));
                byte[] payload = """
                        [{"id":1,"title":"대중 AI 반도체 수출 통제","link":"https://example.org","pubDate":"2026-12-03T10:15:00"}]
                        """.getBytes(StandardCharsets.UTF_8);
                request.getResponseHeaders().set("Content-Type", "application/json");
                request.sendResponseHeaders(200, payload.length);
                request.getResponseBody().write(payload);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        api.start();
        try {
            RecentNewsSearch search = new RecentNewsSearch(true,
                    "http://127.0.0.1:" + api.getAddress().getPort(), 14_000);
            assertThat(search.openSearch(RecentNewsQuery.parse("$n2 미국이 중국에 AI 칩을 못 팔게 하는 조치")))
                    .singleElement().satisfies(article -> {
                        assertThat(article.getTitle()).isEqualTo("대중 AI 반도체 수출 통제");
                        assertThat(article.getPubDate()).isEqualTo(LocalDateTime.of(2026, 12, 3, 10, 15));
                    });
            assertThatThrownBy(() -> search.openSearch(RecentNewsQuery.parse("$n2 HBM4")))
                    .isInstanceOf(HttpServerErrorException.ServiceUnavailable.class);
        } finally {
            api.stop(0);
        }
    }

    @Test
    void luxirUsesTheDedicatedEndpointAndDecodesArticleMetadata() throws Exception {
        HttpServer api = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        api.createContext("/api/news/search2", request -> {
            try (request) {
                request.getRequestBody().readAllBytes();
                byte[] payload = """
                        {"mode":"hybrid","syncing":false,"articles":[{"id":7,"title":"한국 뉴스",
                        "link":"https://example.org","pubDate":"2026-12-03T10:15:00"}]}
                        """.getBytes(StandardCharsets.UTF_8);
                request.getResponseHeaders().set("Content-Type", "application/json");
                request.sendResponseHeaders(200, payload.length);
                request.getResponseBody().write(payload);
            }
        });
        api.start();
        try {
            var search = new RecentNewsSearch(true, "http://127.0.0.1:" + api.getAddress().getPort(), 2000);
            var response = search.luxir(RecentNewsQuery.parse("$뉴스 한국 뉴스"));
            assertThat(response.mode()).isEqualTo("hybrid");
            assertThat(response.syncing()).isFalse();
            assertThat(response.articles().getFirst().getTitle()).isEqualTo("한국 뉴스");
        } finally {
            api.stop(0);
        }
    }

    @Test
    void marketHeadlinesUseLuxirWithExactTermsAndThreeResults() throws Exception {
        HttpServer api = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        api.createContext("/api/news/search2", request -> {
            try (request) {
                var query = new com.fasterxml.jackson.databind.ObjectMapper().readTree(request.getRequestBody());
                if (!query.path("requiredTerms").path(0).asText().equals("코스피") || query.path("size").asInt() != 3) {
                    request.sendResponseHeaders(400, -1);
                    return;
                }
                byte[] payload = """
                        {"mode":"bm25","syncing":false,"articles":[{"id":8,"title":"코스피 상승",
                        "link":"https://example.org","pubDate":"2026-12-03T10:15:00"}]}
                        """.getBytes(StandardCharsets.UTF_8);
                request.getResponseHeaders().set("Content-Type", "application/json");
                request.sendResponseHeaders(200, payload.length);
                request.getResponseBody().write(payload);
            }
        });
        api.start();
        try {
            var search = new RecentNewsSearch(true, "http://127.0.0.1:" + api.getAddress().getPort(), 2000);
            assertThat(search.marketHeadlines(new RecentNewsQuery("코스피", List.of("코스피"), 0, 3)))
                    .singleElement().satisfies(article -> assertThat(article.getTitle()).isEqualTo("코스피 상승"));
        } finally {
            api.stop(0);
        }
    }

    @Test
    void reportsUnavailableWhenNewsSearchIsDisabled() {
        RecentNewsSearch search = new RecentNewsSearch(false, "http://127.0.0.1:1", 14_000);

        assertThatThrownBy(() -> search.openSearch(RecentNewsQuery.parse("$n2 HBM4")))
                .isInstanceOf(RestClientException.class)
                .hasMessage("News search API is disabled");
    }
}
