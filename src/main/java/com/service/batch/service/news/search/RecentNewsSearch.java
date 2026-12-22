package com.service.batch.service.news.search;

import com.service.batch.database.crawling.entity.NewsEntity;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

@Service
public class RecentNewsSearch {
    private final boolean enabled;
    private final RestClient client;
    private final RestClient marketClient;

    public RecentNewsSearch(@Value("${news.search.enabled:false}") boolean enabled,
                            @Value("${news.search.url:http://news-search:18081}") String url,
                            @Value("${news.search.read-timeout-ms:27000}") int readTimeoutMs) {
        if (readTimeoutMs <= 0) {
            throw new IllegalArgumentException("news.search.read-timeout-ms must be positive");
        }
        this.enabled = enabled;
        client = client(url, readTimeoutMs);
        marketClient = client(url, Math.min(readTimeoutMs, 1800));
    }

    private static RestClient client(String url, int readTimeoutMs) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(400);
        factory.setReadTimeout(readTimeoutMs);
        return RestClient.builder().baseUrl(url).requestFactory(factory).build();
    }

    public List<NewsEntity> openSearch(RecentNewsQuery request) {
        return openSearch(client, request);
    }

    public record LuxirPage(String mode, boolean syncing, List<NewsEntity> articles) {}
    private record LuxirResponse(String mode, boolean syncing, Result[] articles) {}

    public LuxirPage luxir(RecentNewsQuery request) {
        if (!enabled) {
            throw new RestClientException("News search API is disabled");
        }
        LuxirResponse response = client.post().uri("/api/news/search2").body(request)
                .retrieve().body(LuxirResponse.class);
        if (response == null || response.articles() == null || response.mode() == null) {
            throw new RestClientException("Incomplete Luxir response");
        }
        return new LuxirPage(response.mode(), response.syncing(), articles(response.articles()));
    }

    public List<NewsEntity> marketHeadlines(RecentNewsQuery request) {
        return openSearch(marketClient, request);
    }

    private List<NewsEntity> openSearch(RestClient client, RecentNewsQuery request) {
        if (!enabled) {
            throw new RestClientException("News search API is disabled");
        }
        Result[] results = client.post().uri("/api/news/search")
                .body(request).retrieve().body(Result[].class);
        if (results == null) {
            throw new RestClientException("Empty response from news search");
        }
        return articles(results);
    }

    private List<NewsEntity> articles(Result[] results) {
        return Arrays.stream(results).map(r -> NewsEntity.builder().id(r.id())
                .title(r.title()).link(r.link()).pubDate(r.pubDate()).build()).toList();
    }

    private record Result(long id, String title, String link, LocalDateTime pubDate) {
    }
}
