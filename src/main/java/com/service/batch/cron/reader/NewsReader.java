package com.service.batch.cron.reader;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.service.batch.cron.common.DelJpaPagingItemReader;
import com.service.batch.cron.enums.NewsKeywordEnum;
import com.service.batch.database.crawling.entity.NewsEntity;
import com.service.batch.database.crawling.entity.NewsSubscribeEntity;
import com.service.batch.database.crawling.repository.NewsREP;
import com.service.batch.database.crawling.repository.NewsSubscribeEntityREP;
import com.service.batch.service.news.api.vo.NaverNewsApiItemVO;
import com.service.batch.service.news.api.vo.NaverNewsApiVO;
import com.service.batch.utils.MattermostUtil;
import com.service.batch.utils.NaverApiUtil;
import jakarta.persistence.EntityManagerFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.StepExecution;
import org.springframework.batch.item.database.JpaPagingItemReader;
import org.springframework.batch.item.support.ListItemReader;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.ResponseEntity;

import java.time.ZoneId;
import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;

@Slf4j
@RequiredArgsConstructor
@Configuration
public class NewsReader {
    private static final int PAGE_SIZE = 100;
    private static final int NAVER_MAX_RESULTS = 1000;
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    public static final String FIND_NAVER_NEWS_API = "findNaverNewsApi";
    public static final String FIND_TOP_15_NEWS = "findTop15News";
    public static final String FIND_TOP_15_NEWS_FLASH = "findTop15NewsFlash";
    public static final String FIND_TOP_15_NEWS_MARKETING = "findTop15NewsMarketing";
    public static final String FIND_TOP_15_NEWS_STOCK = "findTop15NewsStock";
    public static final String FIND_ALL_NEWS_FIX_PAGE_0 = "findAllNewsFixPage0";

    private final NewsREP newsREP;
    private final NaverApiUtil naverApiUtil;
    private final NewsSubscribeEntityREP newsSubscribeEntityREP;
    private final MattermostUtil mattermostUtil;

    @Bean(name = FIND_NAVER_NEWS_API, destroyMethod = "")
    @StepScope
    public ListItemReader<NaverNewsApiItemVO> findNaverNewsApi(
            @Value("#{stepExecution}") StepExecution step, ObjectProvider<NewsCollectionCheckpoint> checkpoints) {
        NewsCollectionCheckpoint checkpoint = checkpoints.getIfAvailable();
        LocalDateTime to = LocalDateTime.now(SEOUL).minusMinutes(5);
        LocalDateTime from = to.minusMinutes(15);
        if (checkpoint != null) {
            var previous = checkpoint.lastNaverCutoff();
            if (previous.isPresent()) {
                LocalDateTime resume = previous.get().minusMinutes(2);
                if (resume.isBefore(to.minusHours(1))) {
                    log.warn("Naver news scan checkpoint is older than the one-hour catch-up window: {}", previous.get());
                    resume = to.minusHours(1);
                }
                if (resume.isBefore(to)) {
                    from = resume;
                }
            }
        }
        step.getExecutionContext().remove(NewsCollectionCheckpoint.NAVER_UNTIL);
        NaverScan scan = collectNaverNews(from, to);
        if (scan.complete()) {
            step.getExecutionContext().putString(NewsCollectionCheckpoint.NAVER_UNTIL, to.toString());
        }
        return new ListItemReader<>(scan.items());
    }

    @Bean(name = FIND_TOP_15_NEWS, destroyMethod = "")
    @StepScope
    public ListItemReader<NewsEntity> findTop15News(@Qualifier("crawlingEntityManagerFactory") EntityManagerFactory entityManagerFactory) {
        List<String> categories = new ArrayList<>(NewsKeywordEnum.getNewsKeywordValue());

        return new ListItemReader<>(
                newsREP.findTop15BySendYnAndCategoryInOrderByIdDesc("n", categories)
        );
    }

    @Bean(name = FIND_TOP_15_NEWS_FLASH, destroyMethod = "")
    @StepScope
    public ListItemReader<NewsEntity> findTop15NewsFlash(@Qualifier("crawlingEntityManagerFactory") EntityManagerFactory entityManagerFactory) {
        LocalDateTime localDateTime = LocalDateTime.now().minusHours(1);
        ;
        return new ListItemReader<>(
                newsREP.findBySendYnAndCategoryInAndCreateDateAfterOrderByIdDesc("n", NewsKeywordEnum.getNewsFlashKeywordValue(), localDateTime)
        );
    }

    @Bean(name = FIND_TOP_15_NEWS_MARKETING, destroyMethod = "")
    @StepScope
    public ListItemReader<NewsEntity> findTop15NewsMarketing(@Qualifier("crawlingEntityManagerFactory") EntityManagerFactory entityManagerFactory) {
        return new ListItemReader<>(
                newsREP.findTop15BySendYnAndCategoryInOrderByIdDesc("n", NewsKeywordEnum.getNewsMarketingKeywordValue())
        );
    }

    @Bean(name = FIND_TOP_15_NEWS_STOCK, destroyMethod = "")
    @StepScope
    public ListItemReader<NewsEntity> findTop15NewsStock(@Qualifier("crawlingEntityManagerFactory") EntityManagerFactory entityManagerFactory) {
        return new ListItemReader<>(
                newsREP.findTop15BySendYnAndCategoryInOrderByIdDesc("n", NewsKeywordEnum.getNewsStockKeywordValue())
        );
    }

    @Bean(name = FIND_ALL_NEWS_FIX_PAGE_0, destroyMethod = "")
    @StepScope
    public JpaPagingItemReader<NewsEntity> newsFindAllFixPage0(@Qualifier("crawlingEntityManagerFactory") EntityManagerFactory entityManagerFactory) {
        JpaPagingItemReader<NewsEntity> reader = new DelJpaPagingItemReader<>();

        reader.setName("jpaPagingItemReader");
        reader.setPageSize(PAGE_SIZE);
        reader.setEntityManagerFactory(entityManagerFactory);
        reader.setQueryString("SELECT e FROM NewsEntity e WHERE e.pubDate < :date order by e.pubDate, e.id");

        HashMap<String, Object> param = new HashMap<>();
        param.put("date", LocalDateTime.now(ZoneId.of("Asia/Seoul")).minusDays(7));
        reader.setParameterValues(param);
        return reader;
    }

    NaverScan collectNaverNews(LocalDateTime from, LocalDateTime to) {
        Map<String, NaverNewsApiItemVO> articles = new LinkedHashMap<>();
        boolean complete = true;

        for (NewsKeywordEnum keyword : NewsKeywordEnum.values()) {
            String s = keyword.getValue();

            boolean reachedWindowStart = false;
            for (int start = 1; start <= NAVER_MAX_RESULTS; start += PAGE_SIZE) {
                List<NaverNewsApiItemVO> items = getItems(s, start);
                boolean olderArticle = false;
                for (NaverNewsApiItemVO item : items) {
                    LocalDateTime published;
                    try {
                        published = naverPublicationTime(item.getPubDate());
                    } catch (DateTimeParseException e) {
                        log.warn("Skipping Naver article with invalid publication date: keyword={}", s);
                        continue;
                    }
                    olderArticle |= published.isBefore(from);
                    if (StringUtils.isNotBlank(item.getLink()) && !published.isBefore(from) && published.isBefore(to)) {
                        item.setCategory(s);
                        articles.putIfAbsent(item.getLink(), item);
                    }
                }
                if (items.size() < PAGE_SIZE || olderArticle) {
                    reachedWindowStart = true;
                    break;
                }
            }
            if (!reachedWindowStart) {
                complete = false;
                log.warn("Naver result limit reached before covering the scan window: keyword={}", s);
            }
        }
        Set<String> newLinks = findNewLinks(articles.keySet());
        List<NaverNewsApiItemVO> news = new ArrayList<>(articles.values().stream()
                .filter(item -> newLinks.contains(item.getLink()))
                .toList());
        Collections.sort(news);
        return new NaverScan(news, complete);
    }

    public static LocalDateTime naverPublicationTime(String timestamp) {
        return ZonedDateTime.parse(Objects.toString(timestamp, ""), DateTimeFormatter.RFC_1123_DATE_TIME)
                .withZoneSameInstant(SEOUL).toLocalDateTime();
    }

    record NaverScan(List<NaverNewsApiItemVO> items, boolean complete) {}

    Set<String> findNewLinks(Collection<String> links) {
        if (links.isEmpty()) {
            return new HashSet<>();
        }

        Set<String> newLinks = new HashSet<>(links);
        List<String> candidates = List.copyOf(newLinks);
        for (int offset = 0; offset < candidates.size(); offset += 500) {
            newLinks.removeAll(newsREP.findExistingLinks(candidates.subList(offset, Math.min(offset + 500, candidates.size()))));
        }
        return newLinks;
    }

    private List<NaverNewsApiItemVO> getItems(String query, int start) {
        try {
            ResponseEntity conn = naverApiUtil.conn("news", query, 100, start, "date");
            String body = (String) conn.getBody();

            ObjectMapper objectMapper = new ObjectMapper();
            NaverNewsApiVO naverNewsApiVO = objectMapper.readValue(body, NaverNewsApiVO.class);

            if (!conn.getStatusCode().is2xxSuccessful() || naverNewsApiVO == null || naverNewsApiVO.getItems() == null) {
                throw new IllegalStateException("Naver news response did not contain a result list");
            }
            return naverNewsApiVO.getItems();
        } catch (JsonProcessingException | IllegalArgumentException e) {
            throw new IllegalStateException("Invalid Naver news response", e);
        }
    }

    private void newsSubscribeAlim(List<NaverNewsApiItemVO> newsEntityVOS) {
        List<NewsSubscribeEntity> all = newsSubscribeEntityREP.findAll();

        for (NaverNewsApiItemVO itemVO : newsEntityVOS) {
            all.stream()
                    .filter(v -> {
                        if (StringUtils.contains(itemVO.getTitle(), v.getKeyword())
                                || StringUtils.contains(itemVO.getDescription(), v.getKeyword())
                        ) {
                            return true;
                        }

                        return false;
                    })
                    .findFirst()
                    .ifPresentOrElse(
                            v -> {
                                mattermostUtil.sendSubNewsChannel(convertNewsMattermostMessage(itemVO));
                            },
                            () -> {

                            }
                    );
        }
    }

    public String convertNewsMattermostMessage(NaverNewsApiItemVO itemVO) {
        StringBuilder result = new StringBuilder();
        DateTimeFormatter dtf = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        String regexEmojis = "[\uD83C-\uDBFF\uDC00-\uDFFF]+";

        String header = "| 시각 | 제목 |\n";
        String line = "| :-:|:--: |\n";
//        String header = "| 시각 | 제목 | 시각 | 제목 |\n";
//        String line = "| :-:|:--:|:-:|:--: |\n";
        result.append(header)
                .append(line);

        String content = "";
        for (int i = 0; i < 1; i++) {
            content += "| " + dtf.format(LocalDateTime.parse(itemVO.getPubDate(), DateTimeFormatter.RFC_1123_DATE_TIME))
                    + " | " + "[" + itemVO.getTitle().replaceAll(regexEmojis, "")
                    .replace("[", "")
                    .replace("]", "")
                    .replace("♥", "")
                    .replace("|", "") + "]" + "(" + itemVO.getLink() + ")";
        }
        content += " |\n";
        result.append(content);


        return result.toString();
    }
}
