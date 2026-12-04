package com.service.batch.cron.reader;

import com.service.batch.cron.enums.GoogleNewsRssSourceEnum;
import com.service.batch.cron.enums.RssNewsSourceEnum;
import com.service.batch.service.news.api.vo.RssNewsItemVO;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.jsoup.parser.Parser;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.item.ExecutionContext;
import org.springframework.batch.item.ItemStreamReader;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

@Slf4j
@Configuration(proxyBeanMethods = false)
public class RssNewsReader {
    public static final String FIND_RSS_NEWS = "findRssNews";
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final int MAX_FEED_BYTES = 2 * 1024 * 1024;
    private static final Set<String> SLOW_FEEDS = Set.of(RssNewsSourceEnum.WASHINGTON_POST_NATIONAL.getUrl());
    private static final Duration DEFAULT_RETRY_DELAY = Duration.ofMinutes(10);
    private static final Duration RATE_LIMIT_RETRY_DELAY = Duration.ofHours(1);
    private static final Duration FORBIDDEN_RETRY_DELAY = Duration.ofMinutes(30);
    private static final Duration REPEAT_WARNING_INTERVAL = Duration.ofHours(1);
    private static final Map<String, String> RSS_ZONE_OFFSETS = Map.of(
            "EST", "-0500", "EDT", "-0400", "CST", "-0600", "CDT", "-0500",
            "MST", "-0700", "MDT", "-0600", "PST", "-0800", "PDT", "-0700", "UTC", "GMT");

    private final RestTemplate http;
    private final RestTemplate slowFeedHttp;
    private final Map<String, FeedFailure> failures = new HashMap<>();

    public RssNewsReader() {
        this(httpClient(4000), httpClient(15000));
    }

    RssNewsReader(RestTemplate http, RestTemplate slowFeedHttp) {
        this.http = http;
        this.slowFeedHttp = slowFeedHttp;
    }

    private static RestTemplate httpClient(int readTimeoutMs) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2500);
        factory.setReadTimeout(readTimeoutMs);
        return new RestTemplate(factory);
    }

    @Bean(name = FIND_RSS_NEWS, destroyMethod = "")
    @StepScope
    public RssArticleReader findRssNews() {
        var feeds = Stream.concat(
                Arrays.stream(RssNewsSourceEnum.values()).map(feed -> new Feed(feed.getSource(), feed.getCategory(), feed.getUrl())),
                Arrays.stream(GoogleNewsRssSourceEnum.values()).map(feed -> new Feed(feed.getSource(), feed.getCategory(), feed.getUrl())))
                .toList();
        return new RssArticleReader(feeds);
    }

    public class RssArticleReader implements ItemStreamReader<RssNewsItemVO> {
        private final List<Feed> feeds;
        private Iterator<RssNewsItemVO> articles;

        RssArticleReader(List<Feed> feeds) {
            this.feeds = feeds;
        }

        @Override
        public void open(ExecutionContext context) {
            articles = collect(feeds, Instant.now()).iterator();
        }

        @Override
        public RssNewsItemVO read() {
            return articles.hasNext() ? articles.next() : null;
        }
    }

    List<RssNewsItemVO> collect(List<Feed> feeds, Instant now) {
        LocalDateTime to = LocalDateTime.ofInstant(now, SEOUL).plusMinutes(5);
        LocalDateTime from = LocalDateTime.ofInstant(now, SEOUL).minusHours(6);
        Map<String, RssNewsItemVO> articles = new LinkedHashMap<>();
        int received = 0;
        int deferred = 0;
        int repeatedFailures = 0;
        for (Feed feed : feeds) {
            FeedFailure previous = failures.get(feed.url());
            if (previous != null && previous.retryAt() != null && now.isBefore(previous.retryAt())) {
                deferred++;
                continue;
            }
            try {
                RestTemplate client = SLOW_FEEDS.contains(feed.url()) ? slowFeedHttp : http;
                List<RssNewsItemVO> items = client.execute(URI.create(feed.url()), HttpMethod.GET, request -> {
                    request.getHeaders().set(HttpHeaders.USER_AGENT, "Mozilla/5.0 news-rss-batch");
                    request.getHeaders().set(HttpHeaders.ACCEPT, "application/rss+xml, application/atom+xml, application/xml, text/xml, */*");
                }, response -> read(feed, response.getBody().readNBytes(MAX_FEED_BYTES + 1)));
                if (items == null) {
                    throw new RestClientException("RSS source returned no response");
                }
                received++;
                failures.remove(feed.url());
                for (RssNewsItemVO item : items) {
                    if (item.getPubDate().isAfter(from) && item.getPubDate().isBefore(to)) {
                        articles.putIfAbsent(item.getLink(), item);
                    }
                }
            } catch (RestClientException error) {
                if (!recordFailure(feed, previous, error, now)) {
                    repeatedFailures++;
                }
            }
        }
        log.info("RSS scan finished: feeds={}, received={}, deferred={}, articlesInWindow={}, failed={}, repeatedFailures={}",
                feeds.size(), received, deferred, articles.size(), feeds.size() - received - deferred, repeatedFailures);
        if (received == 0) {
            throw new RestClientException("No RSS source returned a usable feed");
        }
        return articles.values().stream().sorted(Comparator.naturalOrder()).toList();
    }

    private boolean recordFailure(Feed feed, FeedFailure previous, RestClientException error, Instant now) {
        Instant retryAt = null;
        if (error instanceof HttpClientErrorException.TooManyRequests limited) {
            Instant receivedAt = Instant.now();
            retryAt = receivedAt.plus(retryDelay(limited.getResponseHeaders(), receivedAt));
        } else if (error instanceof HttpClientErrorException.Forbidden) {
            retryAt = now.plus(FORBIDDEN_RETRY_DELAY);
        } else if (error instanceof ResourceAccessException) {
            retryAt = now.plus(DEFAULT_RETRY_DELAY);
        }

        String reason = error.getMostSpecificCause().getClass().getSimpleName();
        boolean warn = previous == null || !reason.equals(previous.reason())
                || !now.isBefore(previous.warnedAt().plus(REPEAT_WARNING_INTERVAL));
        failures.put(feed.url(), new FeedFailure(retryAt, reason, warn ? now : previous.warnedAt()));
        if (!warn) {
            return false;
        }
        if (error instanceof HttpClientErrorException.TooManyRequests) {
            log.warn("RSS feed limited requests: source={}, url={}, nextAttempt={}", feed.source(), feed.url(), retryAt);
        } else {
            log.warn("RSS feed failed: source={}, url={}, reason={}, nextAttempt={}",
                    feed.source(), feed.url(), reason, retryAt);
        }
        return true;
    }

    private static List<RssNewsItemVO> read(Feed feed, byte[] body) throws IOException {
        if (body.length > MAX_FEED_BYTES) {
            throw new RestClientException("RSS feed exceeds the response size limit");
        }
        Element root = Jsoup.parse(new ByteArrayInputStream(body), null, feed.url(), Parser.xmlParser()).children().first();
        if (root == null) {
            throw new RestClientException("RSS feed has no XML root");
        }
        Element container = switch (root.normalName()) {
            case "rss" -> root.selectFirst("channel");
            case "feed", "rdf:rdf" -> root;
            default -> null;
        };
        if (container == null) {
            throw new RestClientException("Unsupported RSS document root: " + root.tagName());
        }
        String itemTag = "feed".equals(root.normalName()) ? "entry" : "item";
        var entries = container.children().stream().filter(child -> itemTag.equals(child.normalName())).toList();
        var articles = entries.stream().map(entry -> article(feed, entry)).flatMap(Optional::stream).toList();
        if (!entries.isEmpty() && articles.isEmpty()) {
            throw new RestClientException("RSS document contains entries but no usable articles");
        }
        return articles;
    }

    private static Optional<RssNewsItemVO> article(Feed feed, Element entry) {
        String title = clean(text(entry, "title"), 255);
        String description = clean(text(entry, "description", "summary"), 4000);
        String link = entry.children().stream()
                .filter(child -> "link".equals(child.normalName()))
                .filter(element -> element.attr("rel").isBlank() || "alternate".equalsIgnoreCase(element.attr("rel")))
                .map(element -> element.hasAttr("href") ? element.attr("abs:href") : element.text())
                .map(String::strip)
                .filter(RssNewsReader::isWebLink)
                .findFirst().orElse("");
        LocalDateTime date = parseDate(text(entry, "pubDate", "published", "dc:date", "date", "updated"));
        if (title.isEmpty() || link.isEmpty() || date == null) {
            return Optional.empty();
        }
        return Optional.of(new RssNewsItemVO(feed.source(), feed.category(), title,
                description.isEmpty() ? title : description, link, date));
    }

    private static String text(Element entry, String... names) {
        for (String name : names) {
            for (Element element : entry.children()) {
                if (element.tagName().equalsIgnoreCase(name) && !element.text().isBlank()) {
                    return element.text();
                }
            }
        }
        return "";
    }

    private static String clean(String value, int limit) {
        String plain = Jsoup.parse(value).text().replace("[", "").replace("]", "")
                .replace("♥", "").replace("|", "").strip();
        return plain.substring(0, plain.offsetByCodePoints(0, Math.min(plain.codePointCount(0, plain.length()), limit)));
    }

    private static boolean isWebLink(String url) {
        try {
            URI uri = URI.create(url);
            return uri.getHost() != null && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()));
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    private static LocalDateTime parseDate(String raw) {
        String value = raw.strip();
        int separator = value.lastIndexOf(' ');
        String suffix = value.substring(separator + 1).toUpperCase(Locale.ROOT);
        if (RSS_ZONE_OFFSETS.containsKey(suffix)) {
            value = value.substring(0, separator + 1) + RSS_ZONE_OFFSETS.get(suffix);
        }
        for (DateTimeFormatter formatter : List.of(DateTimeFormatter.RFC_1123_DATE_TIME, DateTimeFormatter.ISO_ZONED_DATE_TIME)) {
            try {
                return ZonedDateTime.parse(value, formatter).withZoneSameInstant(SEOUL).toLocalDateTime();
            } catch (DateTimeParseException ignored) {
                // Try the next feed date format.
            }
        }
        try {
            return LocalDateTime.parse(value, DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static Duration retryDelay(HttpHeaders headers, Instant now) {
        String value = headers == null ? null : headers.getFirst(HttpHeaders.RETRY_AFTER);
        if (value != null) {
            try {
                Duration delay = value.matches("[0-9]{1,9}") ? Duration.ofSeconds(Long.parseLong(value))
                        : Duration.between(now, ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
                if (delay.isPositive()) {
                    return delay;
                }
            } catch (DateTimeParseException ignored) {
                // The feed omitted a usable retry time.
            }
        }
        return RATE_LIMIT_RETRY_DELAY;
    }

    record Feed(String source, String category, String url) {}

    private record FeedFailure(Instant retryAt, String reason, Instant warnedAt) {}
}
