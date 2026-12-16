package com.service.batch.database.crawling.dto;

import java.time.LocalDateTime;

public record NewsHeadline(String title, String link, LocalDateTime published, String company) {
    public NewsHeadline(String title, String link, LocalDateTime published) {
        this(title, link, published, null);
    }
}
