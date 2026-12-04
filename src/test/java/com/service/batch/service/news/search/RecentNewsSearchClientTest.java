package com.service.batch.service.news.search;

import com.service.batch.database.crawling.entity.NewsEntity;
import com.service.batch.database.crawling.repository.NewsREP;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class RecentNewsSearchClientTest {
    @Test
    @SuppressWarnings("unchecked")
    void waitsForASlowSearchResponseAndFallsBackOnUnavailable() throws Exception {
        NewsREP repository = mock(NewsREP.class);
        NewsEntity fallback = NewsEntity.builder().id(8L).title("기존 검색").build();
        when(repository.findAll(any(Specification.class), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(fallback)));

        HttpServer api = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        api.createContext("/api/news/search", request -> {
            try (request) {
                String body = new String(request.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (!body.contains("미국이 중국에") || !request.getRequestMethod().equals("POST")) {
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
            RecentNewsSearch search = new RecentNewsSearch(repository, true,
                    "http://127.0.0.1:" + api.getAddress().getPort(), 14_000);
            assertThat(search.search(RecentNewsQuery.parse("$n 미국이 중국에 AI 칩을 못 팔게 하는 조치")))
                    .singleElement().satisfies(article -> {
                        assertThat(article.getTitle()).isEqualTo("대중 AI 반도체 수출 통제");
                        assertThat(article.getPubDate()).isEqualTo(LocalDateTime.of(2026, 12, 3, 10, 15));
                    });
            verifyNoInteractions(repository);
            assertThat(search.search(RecentNewsQuery.parse("$n HBM4"))).containsExactly(fallback);
        } finally {
            api.stop(0);
        }
    }
}
