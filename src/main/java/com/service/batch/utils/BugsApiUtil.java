package com.service.batch.utils;

import org.springframework.http.ResponseEntity;

public interface BugsApiUtil {
    ResponseEntity<String> conn(String type, String query, int pageNo, int pagePerCnt);
}
