package com.service.batch.cron.reader;

import com.service.batch.cron.enums.NewsKeywordEnum;
import com.service.batch.cron.reader.NaverNewsBudget.Slot;
import com.service.batch.database.crawling.entity.NewsEntity;
import com.service.batch.database.crawling.repository.NewsREP;
import com.service.batch.service.news.api.vo.NaverNewsApiItemVO;
import com.service.batch.utils.NaverApiUtil;
import com.service.batch.utils.NaverApiUtil.Sort;
import jakarta.persistence.EntityManagerFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.StepExecution;
import org.springframework.batch.item.support.ListItemReader;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.ZoneId;
import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;

import static com.service.batch.utils.NaverApiUtil.LAST_START;
import static com.service.batch.utils.NaverApiUtil.PAGE_SIZE;

@Slf4j
@RequiredArgsConstructor
@Configuration
public class NewsReader {
    private static final int EXTRA_PAGES = (LAST_START - 1) / PAGE_SIZE;
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    public static final String FIND_NAVER_NEWS_API = "findNaverNewsApi";
    public static final String FIND_TOP_15_NEWS = "findTop15News";
    public static final String FIND_TOP_15_NEWS_FLASH = "findTop15NewsFlash";
    public static final String FIND_TOP_15_NEWS_MARKETING = "findTop15NewsMarketing";
    public static final String FIND_TOP_15_NEWS_STOCK = "findTop15NewsStock";

    private final NewsREP newsREP;
    private final NaverApiUtil naverApiUtil;
    private final NaverNewsBudget naverBudget;

    @Bean(name = FIND_NAVER_NEWS_API, destroyMethod = "")
    @StepScope
    public ListItemReader<NaverNewsApiItemVO> findNaverNewsApi(
            @Value("#{stepExecution}") StepExecution step, ObjectProvider<NewsCollectionCheckpoint> checkpoints) {
        step.getExecutionContext().remove(NewsCollectionCheckpoint.NAVER_UNTIL);
        LocalDateTime now = LocalDateTime.now(SEOUL);
        LocalDateTime scheduled = step.getJobParameters().getLocalDateTime("scheduled.at", now);
        var claimed = naverBudget.claim(scheduled, now);
        if (claimed.isEmpty()) {
            return new ListItemReader<>(List.of());
        }

        Slot slot = claimed.get();
        LocalDateTime from = scanStart(slot, now, checkpoints.getIfAvailable());
        NaverScan scan = collectNaverNews(slot, from, now);
        if (scan.complete()) {
            step.getExecutionContext().putString(NewsCollectionCheckpoint.NAVER_UNTIL, now.toString());
        }
        return new ListItemReader<>(scan.items());
    }

    LocalDateTime scanStart(Slot slot, LocalDateTime to, NewsCollectionCheckpoint checkpoint) {
        // Relevance pages can surface late and give no contiguous time watermark.
        if (slot.sort() == Sort.SIM) return to.minusHours(1);
        if (checkpoint != null) {
            var previous = checkpoint.lastNaverCutoff();
            if (previous.isPresent() && previous.get().isBefore(to)) {
                LocalDateTime resume = previous.get().minusMinutes(2);
                return resume.isBefore(to.minusHours(1)) ? to.minusHours(1) : resume;
            }
        }
        return to.minusMinutes(15);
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

    private record Page(NewsKeywordEnum keyword, int number) {
        int start(Slot slot) {
            if (number == 0) return 1;
            // Cover all lower relevance pages in nine slots instead of repeating page two all day.
            int index = slot.sort() == Sort.SIM ? 1 + (slot.index() + number - 1) % EXTRA_PAGES : number;
            return 1 + index * PAGE_SIZE;
        }
    }

    NaverScan collectNaverNews(Slot slot, LocalDateTime from, LocalDateTime to) {
        Map<String, NaverNewsApiItemVO> articles = new LinkedHashMap<>();
        List<Page> pages = new ArrayList<>();
        NewsKeywordEnum.getNaverCollectionKeywords().forEach(keyword -> pages.add(new Page(keyword, 0)));
        boolean complete = slot.sort() == Sort.DATE;
        int calls = 0;

        // Every keyword gets its first page before any keyword gets another.
        while (!pages.isEmpty()) {
            if (calls == NaverNewsBudget.BASE_PER_SLOT) {
                // Keep the 6th and 7th extra calls from always going to the first two keywords.
                Collections.rotate(pages, -slot.extraOffset());
            }
            Page page = pages.removeFirst();
            if (!naverBudget.reserve(slot, page.number() == 0, LocalDateTime.now(SEOUL))) {
                complete = false;
                break;
            }
            String keyword = page.keyword().getValue();
            List<NaverNewsApiItemVO> items = naverApiUtil.news(keyword, page.start(slot), slot.sort());
            calls++;
            LocalDateTime lastPublished = null;
            for (NaverNewsApiItemVO item : items) {
                try {
                    lastPublished = naverPublicationTime(item.getPubDate());
                } catch (DateTimeParseException e) {
                    lastPublished = null;
                    log.warn("Skipping Naver article with invalid publication date: keyword={}", keyword);
                    continue;
                }
                if (StringUtils.isBlank(item.getLink()) || lastPublished.isBefore(from) || !lastPublished.isBefore(to)) {
                    continue;
                }
                item.setCategory(keyword);
                if (page.keyword() == NewsKeywordEnum.NEWS_KEYWORD_0) {
                    articles.put(item.getLink(), item);
                } else {
                    articles.putIfAbsent(item.getLink(), item);
                }
            }
            if (items.size() < PAGE_SIZE || (slot.sort() == Sort.DATE
                    && lastPublished != null && lastPublished.isBefore(from))) {
                continue;
            }
            if (page.number() < EXTRA_PAGES) {
                pages.addLast(new Page(page.keyword(), page.number() + 1));
            } else {
                complete = false;
            }
        }

        Set<String> newLinks = findNewLinks(articles.keySet());
        List<NaverNewsApiItemVO> news = articles.values().stream()
                .filter(item -> newLinks.contains(item.getLink()))
                .sorted(Comparator.comparing(item -> naverPublicationTime(item.getPubDate())))
                .toList();
        log.info("Naver news slot={} sort={} calls={} unique={} new={} windowCovered={}",
                slot.start(), slot.sort(), calls, articles.size(), news.size(), complete);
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
}
