package com.service.batch.service.news.search;

import com.service.batch.database.crawling.entity.NewsEntity;
import com.service.batch.database.crawling.repository.NewsREP;
import com.service.batch.database.crawling.specification.NewsSpec;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

@Service
@Slf4j
public class RecentNewsSearch {
    private final NewsREP repository;
    private final boolean enabled;
    private final RestClient client;

    public RecentNewsSearch(NewsREP repository,
                            @Value("${news.search.enabled:false}") boolean enabled,
                            @Value("${news.search.url:http://news-search:18081}") String url,
                            @Value("${news.search.read-timeout-ms:14000}") int readTimeoutMs) {
        if (readTimeoutMs <= 0) {
            throw new IllegalArgumentException("news.search.read-timeout-ms must be positive");
        }
        this.repository = repository;
        this.enabled = enabled;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(400);
        factory.setReadTimeout(readTimeoutMs);
        this.client = RestClient.builder().baseUrl(url).requestFactory(factory).build();
    }

    public List<NewsEntity> search(RecentNewsQuery request) {
        if (enabled && request.withinIndexWindow()) {
            try {
                Result[] results = client.post().uri("/api/news/search")
                        .body(request).retrieve().body(Result[].class);
                if (results == null) {
                    throw new RestClientException("Empty response from news search");
                }
                return Arrays.stream(results).map(r -> NewsEntity.builder().id(r.id())
                        .title(r.title()).link(r.link()).pubDate(r.pubDate()).build()).toList();
            } catch (RestClientException e) {
                log.warn("News search API unavailable, using database search: {}", e.getClass().getSimpleName());
            }
        }

        PageRequest page = PageRequest.of(request.page(), request.size(), Sort.Direction.DESC, "id");
        return repository.findAll(NewsSpec.searchWith(request.databaseTerms()), page).getContent();
    }

    private record Result(long id, String title, String link, LocalDateTime pubDate) {
    }
}
