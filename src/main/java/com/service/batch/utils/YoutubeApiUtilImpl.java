package com.service.batch.utils;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.util.Map;

@RequiredArgsConstructor
@Service
public class YoutubeApiUtilImpl implements YoutubeApiUtil {
    private static final String SEARCH = "https://www.youtube.com/youtubei/v1/search?prettyPrint=false";
    private final RestTemplate restTemplate;

    @Override
    public ResponseEntity<String> conn(String query) {
        var client = Map.of("clientName", "WEB", "clientVersion", "2.20240715.01.00");
        var body = Map.of("context", Map.of("client", client), "query", query);
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restTemplate.postForEntity(SEARCH, new HttpEntity<>(body, headers), String.class);
    }
}
