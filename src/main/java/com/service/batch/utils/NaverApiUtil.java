package com.service.batch.utils;

import com.service.batch.service.news.api.vo.NaverNewsApiItemVO;

import java.util.List;

public interface NaverApiUtil {
    int PAGE_SIZE = 20;
    int LAST_START = 181;

    enum Sort {
        DATE("date"), SIM("sim");

        private final String value;

        Sort(String value) {
            this.value = value;
        }

        public String value() {
            return value;
        }
    }

    List<NaverNewsApiItemVO> news(String query, int start, Sort sort);
}
