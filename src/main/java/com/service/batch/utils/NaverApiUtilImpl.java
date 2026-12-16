package com.service.batch.utils;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;

@Service
public class NaverApiUtilImpl implements NaverApiUtil{
    private static final String NAVER_API_URL = "https://naverapihub.apigw.ntruss.com";
    private static final String NAVER_API_PATH = "/search/v1/";

    private final RestTemplate restTemplate;
    private final String clientId;
    private final String clientSecret;

    public NaverApiUtilImpl(RestTemplate restTemplate,
                            @Value("${NAVER_API_CLIENT_ID:}") String clientId,
                            @Value("${NAVER_API_CLIENT_SECRET:}") String clientSecret) {
        this.restTemplate = restTemplate;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
    }

    @Override
    public ResponseEntity conn(String path, String query, int display, int start, String sort) {
        if (clientId.isBlank() || clientSecret.isBlank()) {
            throw new IllegalStateException("NAVER_API_CLIENT_ID and NAVER_API_CLIENT_SECRET are required for news search");
        }
        URI uri = UriComponentsBuilder
                .fromUriString(NAVER_API_URL)
                .path(NAVER_API_PATH + path)
                .queryParam("query", query)
                .queryParam("display", display)
                .queryParam("start", start)
                .queryParam("sort", sort)
                .encode()
                .build()
                .toUri();

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-NCP-APIGW-API-KEY-ID", clientId);
        headers.set("X-NCP-APIGW-API-KEY", clientSecret);

        return restTemplate.exchange(uri, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }
}
