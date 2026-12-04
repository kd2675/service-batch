package com.service.batch.cron.reader;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.service.batch.cron.enums.RssNewsSourceEnum;
import com.service.batch.service.news.api.vo.RssNewsItemVO;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class RssNewsReaderTest {
    private final RestTemplate http = new RestTemplate();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(http).build();
    private final RssNewsReader reader = new RssNewsReader(http, http);

    @Test
    void usesTheLongerReadTimeoutOnlyForTheSlowFeed() {
        var slow = RssNewsSourceEnum.WASHINGTON_POST_NATIONAL;
        var washingtonPost = new RssNewsReader.Feed(slow.getSource(), slow.getCategory(), slow.getUrl());
        var standard = feed("standard");
        var slowHttp = new RestTemplate();
        var slowServer = MockRestServiceServer.bindTo(slowHttp).build();
        var emptyFeed = withSuccess("<rss><channel/></rss>", MediaType.APPLICATION_XML);
        slowServer.expect(requestTo(washingtonPost.url())).andRespond(emptyFeed);
        server.expect(requestTo(standard.url())).andRespond(emptyFeed);

        new RssNewsReader(http, slowHttp).collect(List.of(washingtonPost, standard), Instant.now());

        slowServer.verify();
        server.verify();
    }

    @Test
    void readsRssAtomAndRdfAndDeduplicatesTheSameArticle() {
        var rss = feed("rss");
        var atom = feed("atom");
        var rdf = feed("rdf");
        server.expect(requestTo(rss.url())).andRespond(withSuccess("""
                <rss version="2.0"><channel>
                  <item><title>RSS news</title><link>https://rss.test/one</link>
                    <pubDate>Thu, 03 Dec 2026 00:10:00 EST</pubDate></item>
                  <item><title>Outside the window</title><link>https://rss.test/old</link>
                    <pubDate>Wed, 02 Dec 2026 22:00:00 GMT</pubDate></item>
                </channel></rss>
                """, MediaType.APPLICATION_XML));
        server.expect(requestTo(atom.url())).andRespond(withSuccess("""
                <feed xmlns="http://www.w3.org/2005/Atom"><entry>
                  <title>Atom news</title><link rel="self" href="/entry.xml"/>
                  <link rel="alternate" href="/article"/><published>2026-12-03T06:20:00+01:00</published>
                  <updated>2026-12-03T05:40:00Z</updated>
                </entry></feed>
                """, MediaType.APPLICATION_XML));
        server.expect(requestTo(rdf.url())).andRespond(withSuccess("""
                <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
                         xmlns:dc="http://purl.org/dc/elements/1.1/">
                  <item><title>Duplicate RSS news</title><link>https://rss.test/one</link>
                    <dc:date>2026-12-03T05:10:00Z</dc:date></item>
                  <item><title>RDF news</title><link>https://rdf.test/three</link>
                    <dc:date>2026-12-03T05:30:00Z</dc:date></item>
                </rdf:RDF>
                """, MediaType.APPLICATION_XML));

        var articles = reader.collect(List.of(rss, atom, rdf), Instant.parse("2026-12-03T06:00:00Z"));

        assertThat(articles).extracting(RssNewsItemVO::getTitle).containsExactly("RSS news", "Atom news", "RDF news");
        assertThat(articles).extracting(RssNewsItemVO::getLink)
                .containsExactly("https://rss.test/one", "https://rss.test/article", "https://rdf.test/three");
        assertThat(articles).extracting(RssNewsItemVO::getPubDate).containsExactly(
                LocalDateTime.of(2026, 12, 3, 14, 10), LocalDateTime.of(2026, 12, 3, 14, 20),
                LocalDateTime.of(2026, 12, 3, 14, 30));
        server.verify();
    }

    @Test
    void rateLimitAndInvalidFeedDoNotStopHealthyFeeds() {
        var limited = feed("limited");
        var invalid = feed("invalid");
        var healthy = feed("healthy");
        server.expect(requestTo(limited.url())).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, "600"));
        server.expect(requestTo(invalid.url())).andRespond(withSuccess("<html><body>Login</body></html>", MediaType.TEXT_HTML));
        server.expect(requestTo(healthy.url())).andRespond(withSuccess("<rss><channel/></rss>", MediaType.APPLICATION_XML));
        server.expect(requestTo(limited.url())).andRespond(withSuccess("<rss><channel/></rss>", MediaType.APPLICATION_XML));
        Instant now = Instant.now();

        assertThat(reader.collect(List.of(limited, invalid, healthy), now)).isEmpty();
        assertThatThrownBy(() -> reader.collect(List.of(limited), now.plusSeconds(300)))
                .isInstanceOf(RestClientException.class).hasMessage("No RSS source returned a usable feed");
        assertThat(reader.collect(List.of(limited), now.plusSeconds(660))).isEmpty();
        server.verify();
    }

    @Test
    void defersRateLimitedFeedsForAnHourWhenTheRetryHeaderIsMissing() {
        var limited = feed("limited");
        var healthy = feed("healthy");
        var feeds = List.of(limited, healthy);
        var emptyFeed = withSuccess("<rss><channel/></rss>", MediaType.APPLICATION_XML);
        server.expect(requestTo(limited.url())).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        server.expect(requestTo(healthy.url())).andRespond(emptyFeed);
        server.expect(requestTo(healthy.url())).andRespond(emptyFeed);
        server.expect(requestTo(limited.url())).andRespond(emptyFeed);
        server.expect(requestTo(healthy.url())).andRespond(emptyFeed);

        Instant now = Instant.now();
        reader.collect(feeds, now);
        reader.collect(feeds, now.plusSeconds(30 * 60));
        reader.collect(feeds, now.plusSeconds(61 * 60));
        server.verify();
    }

    private RssNewsReader.Feed feed(String name) {
        return new RssNewsReader.Feed(name, "rss-us", "https://rss.test/" + name);
    }

    @Test
    void defersBlockedAndUnreachableFeedsWhileHealthyFeedsContinue() {
        var blocked = feed("blocked");
        var unreachable = feed("unreachable");
        var healthy = feed("healthy");
        var feeds = List.of(blocked, unreachable, healthy);
        Instant now = Instant.parse("2026-12-04T01:00:00Z");

        server.expect(requestTo(blocked.url())).andRespond(withStatus(HttpStatus.FORBIDDEN));
        server.expect(requestTo(unreachable.url())).andRespond(withException(new java.net.SocketTimeoutException()));
        server.expect(requestTo(healthy.url())).andRespond(withSuccess("<rss><channel/></rss>", MediaType.APPLICATION_XML));
        server.expect(requestTo(healthy.url())).andRespond(withSuccess("<rss><channel/></rss>", MediaType.APPLICATION_XML));
        server.expect(requestTo(unreachable.url())).andRespond(withSuccess("<rss><channel/></rss>", MediaType.APPLICATION_XML));
        server.expect(requestTo(healthy.url())).andRespond(withSuccess("<rss><channel/></rss>", MediaType.APPLICATION_XML));

        reader.collect(feeds, now);
        reader.collect(feeds, now.plusSeconds(5 * 60));
        reader.collect(feeds, now.plusSeconds(10 * 60));
        server.verify();
    }

    @Test
    void warnsOnFirstFailureAfterAnHourOnReasonChangeAndAfterRecovery() {
        var intermittent = feed("intermittent");
        var healthy = feed("healthy");
        var feeds = List.of(intermittent, healthy);
        var emptyFeed = withSuccess("<rss><channel/></rss>", MediaType.APPLICATION_XML);
        for (HttpStatus response : List.of(HttpStatus.FORBIDDEN, HttpStatus.FORBIDDEN, HttpStatus.FORBIDDEN,
                HttpStatus.BAD_GATEWAY, HttpStatus.OK, HttpStatus.BAD_GATEWAY)) {
            server.expect(requestTo(intermittent.url())).andRespond(response == HttpStatus.OK ? emptyFeed : withStatus(response));
            server.expect(requestTo(healthy.url())).andRespond(emptyFeed);
        }

        var logger = (Logger) LoggerFactory.getLogger(RssNewsReader.class);
        var log = new ListAppender<ILoggingEvent>();
        log.start();
        logger.addAppender(log);
        try {
            Instant now = Instant.parse("2026-12-04T01:00:00Z");
            for (long minutes : List.of(0L, 30L, 60L, 90L, 95L, 100L)) {
                reader.collect(feeds, now.plusSeconds(minutes * 60));
            }
            assertThat(log.list.stream().filter(event -> Level.WARN.equals(event.getLevel())))
                    .extracting(ILoggingEvent::getFormattedMessage).satisfiesExactly(
                            message -> assertThat(message).contains("reason=Forbidden"),
                            message -> assertThat(message).contains("reason=Forbidden"),
                            message -> assertThat(message).contains("reason=BadGateway"),
                            message -> assertThat(message).contains("reason=BadGateway")
                    );
            assertThat(log.list).extracting(ILoggingEvent::getFormattedMessage)
                    .anySatisfy(message -> assertThat(message).contains("failed=1, repeatedFailures=1"));
        } finally {
            logger.detachAppender(log);
            log.stop();
        }
        server.verify();
    }
}
