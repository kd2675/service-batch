package com.service.batch.utils;

import com.service.batch.database.crawling.dto.HotdealDTO;
import com.service.batch.database.crawling.entity.HotdealEntity;
import com.service.batch.database.crawling.entity.NewsEntity;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;

import static com.service.batch.utils.MattermostTable.Column.center;
import static com.service.batch.utils.MattermostTable.link;

public final class MattermostFeeds {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private MattermostFeeds() {}

    public static String news(List<? extends NewsEntity> articles) {
        var table = new MattermostTable(center("시각"), center("제목"));
        for (var article : articles) {
            table.row(time(article.getPubDate()), link(article.getTitle(), article.getLink()));
        }
        return table.render();
    }

    public static String hotdeals(List<? extends HotdealEntity> deals) {
        var table = dealsTable("시각", "브랜드");
        for (var deal : deals) {
            table.row(time(deal.getCreateDate()), thumbnail(deal.getImg()), link(deal.getTitle(), deal.getLink()),
                    deal.getPriceStr(), deal.getShop());
        }
        return table.render();
    }

    public static String hotdealAlerts(List<HotdealDTO> deals, String keyword) {
        var table = dealsTable("키워드", "날짜");
        for (var deal : deals) {
            String price = deal.getPriceStr();
            table.row(keyword, thumbnail(deal.getImg()), link(deal.getTitle(), deal.getLink()),
                    price == null || price.isBlank() ? "미상" : price, originalTime(deal.getCreatedAt()));
        }
        return table.render();
    }

    private static MattermostTable dealsTable(String first, String last) {
        return new MattermostTable(center(first), center("img"), center("제목"), center("가격"), center(last));
    }

    private static MattermostTable.Cell thumbnail(String url) {
        if (url == null || url.isBlank()) return MattermostTable.image(null, 0);
        String base = url.strip().split("[?#]", 2)[0];
        return MattermostTable.image(base + "?d=100x100", 0);
    }

    private static String time(LocalDateTime date) {
        return date == null ? "-" : TIME.format(date);
    }

    private static String originalTime(String date) {
        if (date == null || date.isBlank()) return "-";
        try {
            return time(LocalDateTime.parse(date));
        } catch (DateTimeParseException unrecognized) {
            return date;
        }
    }
}
