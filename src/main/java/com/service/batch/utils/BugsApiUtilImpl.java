package com.service.batch.utils;

import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;

@RequiredArgsConstructor
@Service
public class BugsApiUtilImpl implements BugsApiUtil {
    private static final String BUGS_API_URL = "https://m.bugs.co.kr";
    private static final String BUGS_API_PATH = "/api/getSearchList";

    private final RestTemplate restTemplate;

    @Override
    public ResponseEntity<String> conn(String type, String query, int pageNo, int pagePerCnt) {
        URI uri = UriComponentsBuilder
                .fromUriString(BUGS_API_URL)
                .path(BUGS_API_PATH)
                .queryParam("type", type)
                .queryParam("query", "{query}")
                .queryParam("page", pageNo)
                .queryParam("size", pagePerCnt)
                .encode()
                .buildAndExpand(query)
                .toUri();

        return restTemplate.getForEntity(uri, String.class);
    }
}
