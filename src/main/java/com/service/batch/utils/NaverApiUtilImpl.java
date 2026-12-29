package com.service.batch.utils;

import com.service.batch.service.news.api.vo.NaverNewsApiItemVO;
import com.service.batch.service.news.api.vo.NaverNewsApiVO;
import jakarta.annotation.PreDestroy;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.util.List;

@Service
public class NaverApiUtilImpl implements NaverApiUtil {
    private static final String NEWS_URL = "https://naverapihub.apigw.ntruss.com/search/v1/news";
    private final RestTemplate restTemplate;
    private final String clientId;
    private final String clientSecret;

    @Autowired
    public NaverApiUtilImpl(@Value("${NAVER_API_CLIENT_ID:}") String clientId,
                            @Value("${NAVER_API_CLIENT_SECRET:}") String clientSecret) {
        this(newsClient(), clientId, clientSecret);
    }

    NaverApiUtilImpl(RestTemplate restTemplate, String clientId, String clientSecret) {
        this.restTemplate = restTemplate;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
    }

    private static RestTemplate newsClient() {
        // One reservation must never turn into multiple calls in the HTTP transport.
        var http = HttpClients.custom().disableAutomaticRetries().disableRedirectHandling()
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setConnectionRequestTimeout(Timeout.ofSeconds(3))
                        .setResponseTimeout(Timeout.ofSeconds(5)).build())
                .build();
        var factory = new HttpComponentsClientHttpRequestFactory(http);
        factory.setConnectTimeout(3000);
        return new RestTemplate(factory);
    }

    @PreDestroy
    void close() throws Exception {
        if (restTemplate.getRequestFactory() instanceof HttpComponentsClientHttpRequestFactory factory) {
            factory.destroy();
        }
    }

    @Override
    public synchronized List<NaverNewsApiItemVO> news(String query, int start, Sort sort) {
        if (clientId.isBlank() || clientSecret.isBlank()) {
            throw new IllegalStateException("NAVER_API_CLIENT_ID and NAVER_API_CLIENT_SECRET are required for news search");
        }
        if (start < 1 || start > LAST_START || (start - 1) % PAGE_SIZE != 0) {
            throw new IllegalArgumentException("Invalid Naver news page start");
        }
        URI uri = UriComponentsBuilder.fromUriString(NEWS_URL)
                .queryParam("query", query)
                .queryParam("display", PAGE_SIZE)
                .queryParam("start", start)
                .queryParam("sort", sort.value())
                .encode().build().toUri();

        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        headers.set("X-NCP-APIGW-API-KEY-ID", clientId);
        headers.set("X-NCP-APIGW-API-KEY", clientSecret);

        try {
            Thread.sleep(100); // Serial requests, at most ten per second.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Naver news request interrupted", interrupted);
        }
        var response = restTemplate.exchange(uri, HttpMethod.GET, new HttpEntity<>(headers), NaverNewsApiVO.class);
        var body = response.getBody();
        if (!response.getStatusCode().is2xxSuccessful() || body == null || body.getItems() == null) {
            throw new IllegalStateException("Naver news response did not contain a result list");
        }
        return body.getItems();
    }
}
