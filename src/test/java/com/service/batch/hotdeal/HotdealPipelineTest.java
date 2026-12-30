package com.service.batch.hotdeal;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.service.batch.cron.writer.MattermostOutbox;
import com.service.batch.database.crawling.entity.HotdealAlimEntity;
import com.service.batch.database.crawling.repository.HotdealAlimEntityREP;
import com.service.batch.database.crawling.repository.MattermostSentREP;
import com.service.batch.hotdeal.HotdealClient.Reply;
import com.service.batch.service.webhook.api.vo.MemberEnum;
import com.service.batch.utils.MattermostUtil;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static com.service.batch.hotdeal.HotdealCollector.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class HotdealPipelineTest {
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 29, 10, 40);
    private final HotdealClient client = mock(HotdealClient.class);
    private final HotdealSettings settings = new HotdealSettings();
    private final HotdealAlimEntityREP rules = mock(HotdealAlimEntityREP.class);
    private final MattermostUtil messages = mock(MattermostUtil.class);
    private final JdbcDataSource db = new JdbcDataSource();
    private HotdealStore store;
    private HotdealCollector collector;
    private HotdealNotifications notifications;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;

    @BeforeEach
    void localDatabase() {
        db.setURL("jdbc:h2:mem:deals-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/ddl/hotdeal_collection.sql"),
                new ClassPathResource("db/ddl/mattermost_outbox.sql")).execute(db);
        var manager = new DataSourceTransactionManager(db);
        jdbc = new JdbcTemplate(db);
        tx = new TransactionTemplate(manager);
        store = new HotdealStore(db, manager);
        collector = new HotdealCollector(settings, store, client);
        var outbox = new MattermostOutbox(db, manager, messages, mock(MattermostSentREP.class));
        var factory = new StaticListableBeanFactory();
        factory.addBean("outbox", outbox);
        notifications = new HotdealNotifications(store, settings, rules, factory.getBeanProvider(MattermostOutbox.class));
        settings.setEnabled(true);
        settings.setUjuOriginsEnabled(false);
    }

    @Test
    void queriesOnlyRecentUnexpiredRowsInStableOrderWithoutTreatingTermsAsWildcards() {
        var items = List.of(
                searchDeal("old", "SSD 2TB", NOW.minusDays(8), false),
                searchDeal("future", "SSD 2TB", NOW.plusMinutes(1), false),
                searchDeal("ended", "SSD 2TB", NOW, true),
                searchDeal("first", "SSD 2TB", NOW.minusHours(2), false),
                searchDeal("second", "SSD 2TB", NOW, false),
                searchDeal("last", "sSd 2TB -20%_sale", NOW, false));
        store.snapshot("SHEET", items, NOW, HotdealStore.State.NEW,
                new HotdealStore.Publication(false, false, false, false), null);
        assertThat(store.search(HotdealQuery.parse("", false), NOW)).extracting(Deal::key)
                .containsExactly("last", "second", "first");
        assertThat(store.search(HotdealQuery.parse("뽐뿌,SSD 2TB,몰,디지털 0 1", false), NOW))
                .extracting(Deal::key).containsExactly("last", "second");
        assertThat(store.search(HotdealQuery.parse("ssd 1 1", false), NOW))
                .extracting(Deal::key).containsExactly("second", "first");
        assertThat(store.search(HotdealQuery.parse("20%_", false), NOW)).extracting(Deal::key).containsExactly("last");
        assertThat(store.search(HotdealQuery.parse("SSD,루리웹", false), NOW)).isEmpty();
        assertThat(store.search(HotdealQuery.parse("ssd' OR 1=1 --", false), NOW)).isEmpty();
        verifyNoInteractions(messages, client);
    }

    private Deal searchDeal(String key, String title, LocalDateTime postedAt, boolean expired) {
        return new Deal("SHEET", key, "PPOMPPU", title, "https://hotdealsheet.com/deal/" + key,
                "KRW", null, null, "몰", "디지털", postedAt, expired);
    }

    @Test
    void providerAndOriginalBoardAreSeparateDimensionsForSearchMatchingAndCounts() {
        var sheet = searchDeal("k", "제품", NOW, false);
        var direct = Deal.fromTitle("PPOMPPU", "direct", "PPOMPPU", "핫딜시트와 동명인 제품",
                "https://www.ppomppu.co.kr/zboard/view.php?id=ppomppu&no=5", "", NOW);
        var uju = Deal.fromTitle("UJU", "offer", "UJU", "뽐뿌 표시가 있는 상품", "https://ujudeal.com/deal/1", "", NOW);
        var watch = new HotdealStore.Publication(false, false, false, false);
        for (var item : List.of(sheet, direct, uju)) {
            store.snapshot(item.provider(), List.of(item), NOW, HotdealStore.State.NEW, watch, null);
        }
        var query = HotdealQuery.parse("핫딜시트,뽐뿌", false);
        assertThat(store.search(query, NOW)).containsExactly(sheet);
        assertThat(HotdealQuery.matches(sheet, query.terms())).isTrue();
        assertThat(HotdealQuery.matches(direct, query.terms())).isFalse();
        assertThat(store.search(HotdealQuery.parse("우주딜", false), NOW)).containsExactly(uju);
        assertThat(store.search(HotdealQuery.parse("뽐뿌", false), NOW)).containsExactlyInAnyOrder(sheet, direct);
        assertThat(HotdealQuery.matches(uju, List.of("뽐뿌"))).isFalse();
        assertThat(store.origins(NOW)).hasSize(3);
        assertThat(store.origins(NOW.plusDays(1).plusSeconds(1))).isEmpty();
        assertThat(HotdealNotifications.results(List.of(sheet,direct,uju)))
                .contains("[핫딜시트](https://hotdealsheet.com/deal/k) | 뽐뿌",
                        "직접 수집 | [뽐뿌](" + DealSource.PPOMPPU.link("5") + ")", "우주딜 | 미확인").doesNotContain("우주딜 | 우주딜");
    }

    @Test
    void alertAndSearchShareAllConditionsAndAnInvalidLegacyRuleCannotMatchEverything() throws Exception {
        settings.setDmEnabled(true);
        subscribe("뽐뿌,ssd", ",");
        healthy();
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)),
                page(deal(3), deal(2).replace("새 상품", "SSD 할인"), deal(1)));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(10));
        assertThat(store.search(HotdealQuery.parse("SSD,뽐뿌", false), NOW.plusMinutes(11)))
                .extracting(Deal::key).containsExactly("item-ppomppu-2");
        assertThat(queue()).isOne();
        assertThat(jdbc.queryForObject("SELECT message FROM MATTERMOST_OUTBOX", String.class))
                .contains("SSD 할인", "뽐뿌,ssd").doesNotContain("새 상품");
        verifyNoInteractions(messages);
    }

    @Test
    void disabledDoesNotRequireTablesOrTouchNetwork() throws Exception {
        settings.setEnabled(false);
        jdbc.execute("DROP TABLE HOTDEAL_SOURCE_STATE");
        assertThat(collector.collect()).isZero();
        assertThat(notifications.queue()).isZero();
        verifyNoInteractions(client, messages, rules);
    }

    @Test
    void dashboardCountsOnlyCommittedNewRowsAndMessagesAndNeverLogsContent() throws Exception {
        settings.setChannelEnabled(true);
        settings.setDirectSources(Set.of());
        when(client.get(SHEET_STATUS, null)).thenReturn(status(false));
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)), page(deal(1), deal(2)), page(deal(1), deal(2)));
        Logger logger = (Logger) LoggerFactory.getLogger("second.operations.batch");
        var captured = new ListAppender<ILoggingEvent>();
        captured.start();
        logger.addAppender(captured);
        try {
            collector.collect(NOW);
            collector.collect(NOW.plusMinutes(10));
            collector.collect(NOW.plusMinutes(20));
            tx.executeWithoutResult(status -> {
                assertThat(notifications.queue(NOW.plusMinutes(21))).isOne();
                status.setRollbackOnly();
            });
            assertThat(queue()).isOne();
            var lines = captured.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertThat(lines).contains(
                    "event=hotdeal_feed job=insHotdealJob result=OK feed=SHEET observed=2 added=1 gaps=0 stale=0",
                    "event=hotdeal_feed job=insHotdealJob result=OK feed=SHEET observed=2 added=0 gaps=0 stale=0",
                    "event=hotdeal_site job=insHotdealJob result=OBSERVED feed=SHEET site=PPOMPPU observed=2 added=1",
                    "event=hotdeal_site job=insHotdealJob result=STALE feed=STATUS site=RULIWEB observed=0 added=0");
            assertThat(lines).filteredOn(line -> line.contains("event=hotdeal_delivery"))
                    .containsExactly("event=hotdeal_delivery job=sendHotdealJob result=QUEUED target=CHANNEL");
            assertThat(lines).allSatisfy(line -> assertThat(line).doesNotContain("상품", "item-ppomppu", "@channel", "https://"));
        } finally {
            logger.detachAppender(captured);
            captured.stop();
        }
    }

    @Test
    void upgradesOldTablesWithoutTurningPreviouslyObservedItemsIntoNotifications() throws Exception {
        healthy();
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)), pageAt("", deal(2),deal(1)));
        collector.collect(NOW);
        jdbc.execute("DROP TABLE HOTDEAL_SHEET_GAP");
        jdbc.execute("ALTER TABLE HOTDEAL_ITEM DROP COLUMN channel_on_confirmation");
        jdbc.execute("ALTER TABLE HOTDEAL_ITEM DROP COLUMN dm_on_confirmation");
        jdbc.update("UPDATE HOTDEAL_ITEM SET is_fallback=TRUE");
        new ResourceDatabasePopulator(new ClassPathResource("db/ddl/hotdeal_upgrade_confirmation.sql"),
                new ClassPathResource("db/ddl/hotdeal_collection.sql")).execute(db);
        settings.setChannelEnabled(true);
        collector.collect(NOW.plusMinutes(10));
        assertThat(store.gaps()).isEmpty();
        assertThat(count("HOTDEAL_ITEM")).isEqualTo(2);
        assertThat(count("HOTDEAL_ITEM WHERE channel_on_confirmation OR dm_on_confirmation")).isZero();
        assertThat(queueAt(11)).isOne();
        assertThat(count("HOTDEAL_DELIVERY")).isOne();
    }

    @Test
    void newPostsBehindOldIdsAreStoredAndSameTargetMatchingTwoKeywordsOnlyQueuesOnce() throws Exception {
        settings.setChannelEnabled(true);
        settings.setDmEnabled(true);
        subscribe("상품", "새");
        when(client.get(SHEET_API, null)).thenReturn(page(deal(900)))
                .thenReturn(page(deal(900), deal(101))).thenReturn(page(deal(101), deal(900)));
        healthy();
        collector.collect(NOW);
        assertThat(queue()).isZero();
        collector.collect(NOW.plusMinutes(10));
        assertThat(queue()).isEqualTo(2);
        collector.collect(NOW.plusMinutes(20));
        assertThat(queue()).isZero();
        assertThat(count("HOTDEAL_ITEM")).isEqualTo(2);
        assertThat(count("HOTDEAL_DELIVERY")).isEqualTo(2);
        assertThat(count("MATTERMOST_OUTBOX")).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT message FROM MATTERMOST_OUTBOX", String.class)).allSatisfy(message ->
                assertThat(message).contains("101", "미상", "상품", "무료", "＠channel", "원장 API | 출처",
                        "[핫딜시트](https://hotdealsheet.com/deal/item-ppomppu-101) | [뽐뿌](" + DealSource.PPOMPPU.link("101") + ")").doesNotContain("900","@channel"));
        verifyNoInteractions(messages);
    }

    @Test
    void shadowRowsAreNotReplayedWhenNotificationsTurnOn() throws Exception {
        healthy();
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)), page(deal(1), deal(2)), page(deal(2), deal(3)));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(10));
        settings.setChannelEnabled(true);
        collector.collect(NOW.plusMinutes(20));
        assertThat(queue()).isOne();
        assertThat(count("HOTDEAL_DELIVERY")).isOne();
        assertThat(jdbc.queryForObject("SELECT message FROM MATTERMOST_OUTBOX", String.class)).contains("상품 3").doesNotContain("상품 2");
    }

    @Test
    void denialIsDurableAcrossWorkersAndDoesNotTryAnotherPathOnTheHost() throws Exception {
        when(client.get(SHEET_API, null)).thenReturn(response(403,"blocked"));
        when(client.direct(DealSource.RULIWEB, null)).thenReturn(direct(77));
        collector.collect(NOW);
        new HotdealCollector(settings, store, client).collect(NOW.plusDays(1));
        assertThat(store.state("SHEET").result()).isEqualTo("DENIED");
        assertThat(count("HOTDEAL_ITEM")).isOne();
        verify(client, times(1)).get(any(), any());
        verify(client, times(2)).direct(DealSource.RULIWEB, null);
    }

    @Test
    void validStatus503RoutesOnlyAffectedSourceAndCachesThatDecision() throws Exception {
        settings.setDirectSources(Set.of(DealSource.RULIWEB, DealSource.PPOMPPU));
        when(client.get(SHEET_API, null)).thenReturn(page(deal(77)));
        when(client.get(SHEET_STATUS, null)).thenReturn(status(false));
        when(client.direct(DealSource.RULIWEB, null)).thenReturn(direct(77));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(10));
        verify(client).get(SHEET_STATUS, null);
        verify(client, never()).direct(eq(DealSource.PPOMPPU), any());
        verify(client, times(2)).direct(DealSource.RULIWEB, null);
        assertThat(store.state("STATUS").stale()).containsExactly("RULIWEB");
        assertThat(count("HOTDEAL_ITEM")).isEqualTo(2);
    }

    @Test
    void missingOutboxNeverFallsBackToASynchronousPost() throws Exception {
        settings.setChannelEnabled(true);
        healthy();
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)), page(deal(1), deal(2)));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(10));
        var unavailable = new HotdealNotifications(store, settings, rules,
                new StaticListableBeanFactory().getBeanProvider(MattermostOutbox.class));
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> unavailable.queue(NOW.plusMinutes(11))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("outbox unavailable");
        assertThat(count("HOTDEAL_DELIVERY")).isZero();
        verifyNoInteractions(messages);
        assertThat(queue()).isOne();
    }

    @Test
    void disabledFallbackStillCollectsButDoesNotPublishWhenThePrimaryIsDown() throws Exception {
        settings.setChannelEnabled(true);
        settings.setDmEnabled(true);
        healthy();
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)), response(403,""));
        when(client.direct(DealSource.RULIWEB, null)).thenReturn(direct(42));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(10));
        assertThat(count("HOTDEAL_ITEM")).isEqualTo(2);
        assertThat(queue()).isZero();
        verifyNoInteractions(messages, rules);
    }

    @Test
    void retryAfterIsSharedAndDoesNotDeactivateHealthySecondary() throws Exception {
        settings.setDirectSources(Set.of());
        settings.setUjuEnabled(true);
        when(client.get(SHEET_API, null)).thenReturn(new Reply(429, new byte[0], "7200", null));
        when(client.get(UJU_API, null)).thenReturn(response(200, """
                {"latest_deals":[{"id":3,"title":"상품","price_krw":3200,"shipping_krw":0,"total_krw":3200,
                "url":"https://ujudeal.com/deal/3","observed_at":"2026-12-29T01:40:00Z"}]}
                """));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(70));
        assertThat(store.state("SHEET").next()).isEqualTo(NOW.plusHours(2));
        assertThat(retryAt(NOW, 1, true, "Tue, 29 Dec 2026 04:40:00 GMT")).isEqualTo(NOW.plusHours(3));
        verify(client, times(1)).get(SHEET_API, null);
        verify(client, never()).get(SHEET_RSS, null);
        verify(client, times(2)).get(UJU_API, null);
        assertThat(count("HOTDEAL_ITEM")).isOne();
    }

    @Test
    void invalidHtmlIsAnErrorAndNotANormalEmptyRun() throws Exception {
        settings.setDirectSources(Set.of());
        when(client.get(SHEET_API, null)).thenReturn(response(200, "<html>blocked</html>"));
        when(client.get(SHEET_RSS, null)).thenReturn(response(502, ""));
        assertThatThrownBy(() -> collector.collect(NOW)).isInstanceOf(IllegalStateException.class);
        assertThat(store.state("SHEET").result()).isEqualTo("INVALID_FEED");
        assertThat(store.state("SHEET_RSS").result()).isEqualTo("HTTP_502");
        assertThat(count("HOTDEAL_ITEM")).isZero();
    }

    @Test
    void invalidJsonFallsBackToRssAndJsonRecoveryDoesNotRepublishSameSlug() throws Exception {
        settings.setDirectSources(Set.of());
        settings.setPublishFallback(true);
        settings.setChannelEnabled(true);
        when(client.get(SHEET_API, null)).thenReturn(page(deal(8)), response(200,"{}"), page(deal(8),deal(9)));
        healthy();
        when(client.get(SHEET_RSS, null)).thenReturn(new Reply(200,
                DealParserTest.rss("https://hotdealsheet.com/deal/item-ppomppu-9", "[몰] 상품 9"), null, "v1"));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(10));
        assertThat(queue()).isOne();
        collector.collect(NOW.plusMinutes(20));
        assertThat(queue()).isZero();
        assertThat(count("HOTDEAL_ITEM")).isEqualTo(2);
        assertThat(store.state("SHEET").failures()).isZero();
        assertThat(store.state("SHEET_RSS").etag()).isEqualTo("v1");
    }

    @Test
    void cursorIsEncodedOnceAndStopsAtOverlap() throws Exception {
        healthy();
        when(client.get(SHEET_API, null)).thenReturn(page(deal(11)), page(deal(12)));
        URI next = URI.create(SHEET_API + "?cursor=x%2B%2F%3D%3D%26");
        when(client.get(next, null)).thenReturn(page(deal(13), deal(11)));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(10));
        verify(client).get(next, null);
        assertThat(count("HOTDEAL_ITEM")).isEqualTo(3);
    }

    @Test
    void fullPagesResumeAfterRestartWithoutBlockingFreshPosts() throws Exception {
        healthy();
        when(client.get(SHEET_API, null)).thenReturn(range(30, "old"), range(121, "p2"), range(122, "new"));
        when(client.get(cursor("p2"), null)).thenReturn(range(91, "p3"));
        when(client.get(cursor("p3"), null)).thenReturn(range(61, "p4"));
        when(client.get(cursor("p4"), null)).thenReturn(range(31, "old"));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(10));
        assertThat(count("HOTDEAL_ITEM")).isEqualTo(120);
        assertThat(store.state("SHEET").result()).isEqualTo("PARTIAL");
        assertThat(store.state("SHEET").success()).isEqualTo(NOW);
        verify(client, never()).get(cursor("p4"), null);
        new HotdealCollector(settings, store, client).collect(NOW.plusMinutes(20));
        assertThat(count("HOTDEAL_ITEM")).isEqualTo(122);
        assertThat(store.state("SHEET").result()).isEqualTo("OK");
        verify(client).get(cursor("p4"), null);
    }

    @Test
    void failedSecondPageKeepsFirstPageAndRetriesOnlyUnfinishedWork() throws Exception {
        healthy();
        settings.setChannelEnabled(true);
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)), pageAt("next", deal(3)), pageAt("next", deal(3)));
        when(client.get(cursor("next"), null)).thenReturn(response(502, ""), page(deal(2), deal(1)));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(10));
        assertThat(store.state("SHEET").result()).isEqualTo("PARTIAL");
        assertThat(count("HOTDEAL_ITEM")).isEqualTo(2);
        assertThat(queueAt(11)).isOne();
        collector.collect(NOW.plusMinutes(20));
        assertThat(count("HOTDEAL_ITEM")).isEqualTo(3);
        assertThat(queueAt(21)).isOne();
        assertThat(count("HOTDEAL_DELIVERY")).isEqualTo(2);
        verify(client, times(2)).get(cursor("next"), null);
    }

    @Test
    void aBrokenCursorDoesNotBlockTheHeadOrAdvanceTheLastCompleteScan() throws Exception {
        healthy();
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)), pageAt("missing", deal(3)), page(deal(4),deal(3)),
                page(deal(5),deal(4)), page(deal(6),deal(5)));
        when(client.get(cursor("missing"), null)).thenReturn(response(502, ""), response(502, ""), page(deal(2),deal(1)));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(10));
        collector.collect(NOW.plusMinutes(20));
        assertThat(store.state("SHEET_PAGE").next()).isEqualTo(NOW.plusMinutes(40));
        collector.collect(NOW.plusMinutes(30));
        verify(client, times(2)).get(cursor("missing"), null);
        assertThat(count("HOTDEAL_ITEM WHERE external_key='item-ppomppu-5'")).isOne();
        assertThat(store.state("SHEET").success()).isEqualTo(NOW);
        assertThat(store.gaps()).containsExactly("missing");
        collector.collect(NOW.plusMinutes(40));
        assertThat(store.gaps()).isEmpty();
        assertThat(count("HOTDEAL_ITEM")).isEqualTo(6);
        assertThat(store.state("SHEET_PAGE").failures()).isZero();
        assertThat(store.state("SHEET").success()).isEqualTo(NOW.plusMinutes(40));
    }

    @Test
    void aRateLimitedCursorPausesTheWholeHostButKeepsTheConfirmedFirstPage() throws Exception {
        healthy();
        settings.setDirectSources(Set.of());
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)), pageAt("limited", deal(2)));
        var received = NOW.plusMinutes(30).plusSeconds(8);
        when(client.get(cursor("limited"), null)).thenReturn(new Reply(429, new byte[0], "7200", null, false, received));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(30));
        assertThat(store.gaps()).containsExactly("limited");
        assertThat(store.state("SHEET_PAGE").result()).isEqualTo("THROTTLED");
        assertThat(store.state("SHEET_PAGE").next()).isEqualTo(received.plusHours(2));
        assertThat(count("HOTDEAL_ITEM")).isEqualTo(2);
        assertThatThrownBy(() -> collector.collect(NOW.plusMinutes(100))).isInstanceOf(IllegalStateException.class);
        verify(client, times(2)).get(SHEET_API, null);
        verify(client).get(SHEET_STATUS, null);
        verify(client, never()).get(SHEET_RSS, null);
    }

    @Test
    void repeatedCursorIsBoundedAndCannotMasqueradeAsACompleteScan() throws Exception {
        healthy();
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)),pageAt("stuck",deal(3)));
        when(client.get(cursor("stuck"), null)).thenReturn(pageAt("stuck",deal(2)));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(10));
        collector.collect(NOW.plusMinutes(20));
        verify(client, times(2)).get(cursor("stuck"), null);
        assertThat(store.gaps()).containsExactly("stuck");
        assertThat(store.state("SHEET").result()).isEqualTo("PARTIAL");
        assertThat(store.state("SHEET").success()).isEqualTo(NOW);
    }

    @Test
    void rolledBackPageStateDoesNotAdvanceItemsOrCursors() throws Exception {
        healthy();
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)), pageAt("next", deal(2)));
        when(client.get(cursor("next"), null)).thenReturn(response(500, ""));
        collector.collect(NOW);
        tx.executeWithoutResult(status -> {
            try {
                collector.collect(NOW.plusMinutes(10));
            } catch (InterruptedException failure) {
                throw new AssertionError(failure);
            }
            assertThat(store.gaps()).containsExactly("next");
            status.setRollbackOnly();
        });
        assertThat(count("HOTDEAL_ITEM")).isOne();
        assertThat(store.state("SHEET_PAGE").result()).isEqualTo("NEW");
        assertThat(store.gaps()).isEmpty();
        assertThat(store.state("SHEET").success()).isEqualTo(NOW);
    }

    @Test
    void rssIsNotAJsonCheckpointAndOnlyFreshUnpublishedRowsArePromoted() throws Exception {
        healthy();
        settings.setChannelEnabled(true);
        settings.setDirectSources(Set.of());
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)), response(502,""),
                range(32, "p2"), range(32, "p2"));
        when(client.get(SHEET_RSS, null)).thenReturn(sheetRss(32));
        when(client.get(cursor("p2"), null)).thenReturn(page(deal(2), deal(1)));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(10));
        assertThat(queueAt(11)).isZero();
        collector.collect(NOW.plusMinutes(20));
        assertThat(count("HOTDEAL_ITEM")).isEqualTo(32);
        assertThat(count("HOTDEAL_ITEM WHERE is_fallback")).isZero();
        assertThat(queueAt(21)).isEqualTo(3);
        assertThat(count("HOTDEAL_DELIVERY")).isEqualTo(31);
        assertThat(count("HOTDEAL_ITEM WHERE channel_pending")).isZero();
        for (int part = 0; part < 3; part++) {
            String id = HotdealDigest.id(NOW.plusMinutes(21), part);
            assertThat(jdbc.queryForObject("SELECT message FROM MATTERMOST_OUTBOX WHERE id=?", String.class, id))
                    .contains("새 핫딜 " + (part < 2 ? 15 : 1) + "건", (part + 1) + "/3", "$핫딜 0 10");
        }
        collector.collect(NOW.plusMinutes(26));
        assertThat(queueAt(27)).isZero();
        verify(client).get(cursor("p2"), null);
    }

    @Test
    void rssCapturedWhenChannelWasOffStaysSilentOnConfirmation() throws Exception {
        healthy();
        settings.setDirectSources(Set.of());
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)), response(502,""), page(deal(2), deal(1)));
        when(client.get(SHEET_RSS, null)).thenReturn(sheetRss(2));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(10));
        settings.setChannelEnabled(true);
        collector.collect(NOW.plusMinutes(20));
        assertThat(queueAt(21)).isZero();
        assertThat(count("HOTDEAL_ITEM WHERE is_fallback")).isZero();
    }

    @Test
    void confirmationPreservesTheOriginalDmAudienceAndVerifiedLinkAcrossReplays() throws Exception {
        healthy();
        settings.setDirectSources(Set.of());
        settings.setDmEnabled(true);
        settings.setDetailLimit(1);
        subscribe("상품", "새");
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)), response(502,""), page(deal(2), deal(1)));
        when(client.get(SHEET_RSS, null)).thenReturn(sheetRss(2));
        URI detail = URI.create(SHEET_API + "/item-ppomppu-2");
        when(client.get(detail, null)).thenReturn(response(200, """
                {"deal":{"slug":"item-ppomppu-2","sourceSlug":"ppomppu","isExpired":false,
                "sourceUrl":"https://www.ppomppu.co.kr/zboard/view.php?id=ppomppu&page=1&no=2"}}
                """));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(10));
        settings.setChannelEnabled(true);
        collector.collect(NOW.plusMinutes(20));
        collector.collect(NOW.plusMinutes(26));
        assertThat(queueAt(27)).isOne();
        assertThat(jdbc.queryForObject("SELECT category FROM MATTERMOST_OUTBOX", String.class)).isEqualTo("hotdeal-feed-dm");
        assertThat(jdbc.queryForObject("SELECT message FROM MATTERMOST_OUTBOX", String.class))
                .contains("https://www.ppomppu.co.kr/zboard/view.php?id=ppomppu&no=2");
        verify(client).get(detail, null);
    }

    @Test
    void delayedConfirmationDoesNotReleaseAnOldPost() throws Exception {
        healthy();
        settings.setDirectSources(Set.of());
        settings.setChannelEnabled(true);
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)), response(502,""), page(deal(2), deal(1)));
        when(client.get(SHEET_RSS, null)).thenReturn(sheetRss(2));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(10));
        assertThat(count("HOTDEAL_ITEM WHERE channel_on_confirmation")).isOne();
        collector.collect(NOW.plusMinutes(70));
        assertThat(count("HOTDEAL_ITEM WHERE channel_on_confirmation OR channel_pending")).isZero();
        assertThat(queueAt(71)).isZero();
    }

    @Test
    void detailThrottleKeepsValidatedListAndStopsFurtherRequestsOnTheHost() throws Exception {
        healthy();
        settings.setDirectSources(Set.of());
        settings.setDetailLimit(2);
        settings.setChannelEnabled(true);
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)), page(deal(2), deal(3), deal(1)));
        when(client.get(URI.create(SHEET_API + "/item-ppomppu-2"), null))
                .thenReturn(new Reply(429, new byte[0], "7200", null));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(30));
        assertThat(count("HOTDEAL_ITEM")).isEqualTo(3);
        assertThat(queueAt(31)).isOne();
        assertThat(count("HOTDEAL_DELIVERY")).isEqualTo(2);
        assertThatThrownBy(() -> collector.collect(NOW.plusMinutes(100))).isInstanceOf(IllegalStateException.class);
        verify(client, times(2)).get(SHEET_API, null);
        verify(client).get(SHEET_STATUS, null);
        verify(client, never()).get(URI.create(SHEET_API + "/item-ppomppu-3"), null);
        verify(client, never()).get(SHEET_RSS, null);
    }

    @Test
    void staleAcrossAllSevenSitesEnablesFreshUjuPostsEvenWithSuccessfulHttp() throws Exception {
        settings.setUjuEnabled(true);
        settings.setPublishFallback(true);
        settings.setChannelEnabled(true);
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)));
        when(client.get(SHEET_STATUS, null)).thenReturn(response(503, """
                {"checkedAt":"2026-12-29T01:40:00Z","ok":false,"sources":[],
                 "stale":["ppomppu","clien","damoang","arcalive","eomisae","ruliweb","quasarzone"]}
                """));
        when(client.direct(DealSource.RULIWEB, null)).thenReturn(response(403, ""));
        when(client.get(UJU_API, null)).thenReturn(uju(1), uju(2));
        collector.collect(NOW);
        assertThat(queueAt(1)).isZero();
        collector.collect(NOW.plusMinutes(10));
        assertThat(queueAt(11)).isOne();
        assertThat(jdbc.queryForObject("SELECT message FROM MATTERMOST_OUTBOX", String.class)).contains("우주딜 상품 2");
        assertThat(store.state("STATUS").stale()).hasSize(7);
    }

    @Test
    void optInUjuPublishesNewOffersEvenWhenSheetIsAvailable() throws Exception {
        settings.setUjuEnabled(true);
        settings.setPublishFallback(true);
        settings.setChannelEnabled(true);
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)));
        when(client.get(SHEET_STATUS, null)).thenReturn(status(false));
        when(client.direct(DealSource.RULIWEB, null)).thenReturn(response(403, ""));
        when(client.get(UJU_API, null)).thenReturn(uju(1), uju(2));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(10));
        assertThat(queueAt(11)).isOne();
        assertThat(count("HOTDEAL_DELIVERY")).isOne();
        assertThat(jdbc.queryForObject("SELECT message FROM MATTERMOST_OUTBOX", String.class))
                .contains("우주딜 상품 2").doesNotContain("우주딜 상품 1");
    }

    @Test
    void pausedTargetsKeepTheirOwnQueueUntilReenabledWithoutReplayingOtherTarget() throws Exception {
        healthy();
        settings.setChannelEnabled(true);
        settings.setDmEnabled(true);
        subscribe("상품", "새");
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)), page(deal(2),deal(1)));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(10));
        settings.setChannelEnabled(false);
        settings.setDmEnabled(false);
        assertThat(queueAt(11)).isZero();
        assertThat(count("HOTDEAL_ITEM WHERE channel_pending AND dm_pending")).isOne();
        settings.setChannelEnabled(true);
        assertThat(queueAt(12)).isOne();
        assertThat(count("HOTDEAL_ITEM WHERE dm_pending AND NOT channel_pending")).isOne();
        settings.setDmEnabled(true);
        assertThat(queueAt(13)).isOne();
        assertThat(queueAt(14)).isZero();
        assertThat(count("HOTDEAL_DELIVERY")).isEqualTo(2);
    }

    @Test
    void laterExplicitExpiryCancelsPendingItemAndCannotBeUndoneByCachedPage() throws Exception {
        healthy();
        settings.setChannelEnabled(true);
        String expired = deal(2).replace("\"price\":null", "\"price\":null,\"isExpired\":true");
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)), page(deal(2),deal(1)),
                page(expired, deal(1)), page(deal(2), deal(1)));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(10));
        collector.collect(NOW.plusMinutes(20));
        collector.collect(NOW.plusMinutes(26));
        assertThat(queueAt(27)).isZero();
        assertThat(count("HOTDEAL_ITEM WHERE is_expired AND NOT channel_pending")).isOne();
    }

    @Test
    void recoveredSheetAndDirectBoardAgreeOnEquivalentShippingSpelling() throws Exception {
        settings.setChannelEnabled(true);
        settings.setPublishFallback(true);
        healthy();
        String restored = deal(77).replace("ppomppu","ruliweb").replace("새 상품 77 @channel","[몰] 상품 (10,000원/무료배송)")
                .replace("\"price\":null","\"price\":10000");
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)), response(503,""), page(restored,deal(1)));
        when(client.get(SHEET_RSS, null)).thenReturn(response(502,""));
        when(client.direct(DealSource.RULIWEB, null)).thenReturn(new Reply(200,
                DealParserTest.rss("https://bbs.ruliweb.com/market/board/1020/read/77", "[몰] 상품 (10,000원/무배)"), null, null));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(10));
        assertThat(queueAt(11)).isOne();
        collector.collect(NOW.plusMinutes(20));
        assertThat(queueAt(21)).isZero();
        assertThat(count("HOTDEAL_DELIVERY")).isOne();
    }

    @Test
    void preservesForeignCurrencyThroughStorageAndTheOutbox() throws Exception {
        settings.setChannelEnabled(true);
        healthy();
        String usd = deal(2).replace("ppomppu","damoang").replace("KRW","USD")
                .replace("새 상품 2 @channel","이어폰 $109.95").replace("\"price\":null", "\"price\":110");
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)), page(usd, deal(1)));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(10));
        assertThat(queue()).isOne();
        assertThat(jdbc.queryForObject("SELECT price_amount FROM HOTDEAL_ITEM WHERE currency='USD'", java.math.BigDecimal.class))
                .isEqualByComparingTo("109.95");
        assertThat(jdbc.queryForObject("SELECT message FROM MATTERMOST_OUTBOX", String.class))
                .contains("109.95 USD").doesNotContain("110원");
    }

    @Test
    void detailBudgetAppliesOnlyToNewPostsAndExpiredOnesStaySilent() throws Exception {
        settings.setChannelEnabled(true);
        settings.setDetailLimit(1);
        healthy();
        when(client.get(SHEET_API, null)).thenReturn(page(deal(7)), page(deal(7), deal(8), deal(9)), page(deal(8), deal(9)));
        URI detail = URI.create(SHEET_API + "/item-ppomppu-8");
        when(client.get(detail, null)).thenReturn(response(200, """
                {"deal":{"slug":"item-ppomppu-8","sourceSlug":"ppomppu","isExpired":true,
                "sourceUrl":"https://www.ppomppu.co.kr/zboard/view.php?id=ppomppu&no=8"}}
                """));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(10));
        collector.collect(NOW.plusMinutes(20));
        verify(client).get(detail, null);
        verify(client, never()).get(URI.create(SHEET_API + "/item-ppomppu-7"), null);
        verify(client, never()).get(URI.create(SHEET_API + "/item-ppomppu-9"), null);
        assertThat(queue()).isOne();
        assertThat(count("HOTDEAL_DELIVERY")).isOne();
        assertThat(jdbc.queryForObject("SELECT link FROM HOTDEAL_ITEM WHERE is_expired=TRUE", String.class))
                .isEqualTo("https://www.ppomppu.co.kr/zboard/view.php?id=ppomppu&no=8");
    }

    @Test
    void samePostThroughTheDirectFeedAndRecoveredServiceOnlyQueuesOnce() throws Exception {
        settings.setChannelEnabled(true);
        settings.setPublishFallback(true);
        healthy();
        when(client.get(SHEET_API, null)).thenReturn(page(deal(4)), response(503,""),
                page(deal(4),deal(5).replace("ppomppu", "ruliweb")));
        when(client.get(SHEET_RSS, null)).thenReturn(response(502,""));
        when(client.direct(DealSource.RULIWEB, null)).thenReturn(new Reply(200,
                DealParserTest.rss("https://bbs.ruliweb.com/market/board/1020/read/5", "새 상품 5 @channel"), null, "v1"));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(10));
        assertThat(queue()).isOne();
        collector.collect(NOW.plusMinutes(20));
        assertThat(queue()).isZero();
        assertThat(count("HOTDEAL_ITEM")).isEqualTo(3);
        assertThat(count("HOTDEAL_DELIVERY")).isOne();
    }

    @Test
    void notModifiedIsSuccessOnlyAfterAValidatedFeed() throws Exception {
        settings.setEnabled(true);
        when(client.get(SHEET_API, null)).thenReturn(response(403,""));
        when(client.direct(DealSource.RULIWEB, null)).thenReturn(new Reply(200, direct(14).body(), null, "v1"));
        when(client.direct(DealSource.RULIWEB, "v1")).thenReturn(response(304,""));
        collector.collect(NOW);
        assertThat(collector.collect(NOW.plusMinutes(10))).isZero();
        assertThat(store.state("RULIWEB").result()).isEqualTo("UNCHANGED");
        assertThat(count("HOTDEAL_ITEM")).isOne();
    }

    @Test
    void outboxAndDeliveryReservationRollbackAndCompetingTransactionsQueueOnce() throws Exception {
        settings.setChannelEnabled(true);
        healthy();
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)), page(deal(1),deal(2)));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(10));
        tx.executeWithoutResult(status -> {
            assertThat(notifications.queue(NOW.plusMinutes(15))).isOne();
            status.setRollbackOnly();
        });
        assertThat(count("MATTERMOST_OUTBOX")).isZero();
        assertThat(count("HOTDEAL_DELIVERY")).isZero();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(this::queue);
            var second = executor.submit(this::queue);
            assertThat(first.get(5, TimeUnit.SECONDS) + second.get(5, TimeUnit.SECONDS)).isOne();
        }
        assertThat(count("MATTERMOST_OUTBOX")).isOne();
        assertThat(count("HOTDEAL_DELIVERY")).isOne();
        store.cleanup(NOW.plusDays(16));
        assertThat(count("HOTDEAL_ITEM")).isZero();
        assertThat(count("HOTDEAL_DELIVERY")).isZero();
        assertThat(count("MATTERMOST_OUTBOX")).isOne();
        verifyNoInteractions(messages);
    }

    @Test
    void newItemsDuringRepeatedSlotWaitUntilNextDigestAndNoIdlePostIsCreated() {
        settings.setChannelEnabled(true);
        var publish = new HotdealStore.Publication(false, false, true, false);
        store.snapshot("SHEET", List.of(searchDeal("one", "첫 상품", NOW, false)), NOW, HotdealStore.State.NEW, publish, null);
        assertThat(queueAt(12)).isOne();
        store.snapshot("SHEET", List.of(searchDeal("two", "둘째", NOW.plusMinutes(13), false)),
                NOW.plusMinutes(13), HotdealStore.State.NEW, publish, null);
        assertThat(queueAt(14)).isZero();
        assertThat(count("HOTDEAL_ITEM WHERE channel_pending")).isOne();
        assertThat(queueAt(17)).isOne();
        assertThat(queueAt(32)).isZero();
        assertThat(count("MATTERMOST_OUTBOX WHERE category='hotdeal-digest'")).isEqualTo(2);
    }

    @Test
    void eachFiveMinuteWindowCanPublishOnceEvenWithinTheSameHalfHour() {
        settings.setChannelEnabled(true);
        var publish = new HotdealStore.Publication(false, false, true, false);
        for (int minute : List.of(20, 25, 30)) {
            var seen = NOW.plusMinutes(minute);
            store.snapshot("SHEET", List.of(searchDeal("d" + minute, "상품 " + minute, seen, false)),
                    seen, HotdealStore.State.NEW, publish, null);
            assertThat(queueAt(minute + 2)).isOne();
            assertThat(HotdealDigest.id(seen.plusMinutes(4).plusSeconds(59))).isEqualTo(HotdealDigest.id(seen));
            assertThat(queueAt(minute + 4)).isZero();
            assertThat(jdbc.queryForObject("SELECT message FROM MATTERMOST_OUTBOX WHERE id=?", String.class,
                    HotdealDigest.id(seen))).contains("**새 핫딜 1건** · 12-29 " + seen.plusMinutes(2).toLocalTime()
                    + " 기준 · 5분 간격\n\n| 게시 시각 | 상품 | 가격 | 배송비 | 판매처 | 원장 API | 출처 |",
                    "| " + seen.toLocalTime() + " | [상품 " + minute + "]", "`$핫딜 0 10`");
        }
        assertThat(count("HOTDEAL_DELIVERY")).isEqualTo(3);
        assertThat(count("MATTERMOST_OUTBOX")).isEqualTo(3);
    }

    @Test
    void longEncodedLinksFitDmLimitWithoutDroppingItems() {
        settings.setDmEnabled(true);
        subscribe("상품", "새");
        var deals = IntStream.range(1, 6).mapToObj(i -> {
            String key = "한".repeat(200) + "-ppomppu-" + i;
            return new Deal("SHEET", key, "PPOMPPU", "상품 " + i, Deal.sheetLink(key), "KRW",
                    null, null, "몰", "", NOW, false);
        }).toList();
        store.snapshot("SHEET", deals, NOW, HotdealStore.State.NEW,
                new HotdealStore.Publication(false, false, false, true), null);
        assertThat(queueAt(2)).isEqualTo(2);
        assertThat(count("HOTDEAL_DELIVERY")).isEqualTo(5);
        var bodies = jdbc.queryForList("SELECT message FROM MATTERMOST_OUTBOX", String.class);
        assertThat(bodies).allSatisfy(body -> assertThat(body).hasSizeLessThanOrEqualTo(15000));
        for (Deal deal : deals) {
            assertThat(String.join("\n", bodies)).containsOnlyOnce("[" + deal.title() + "](" + deal.link() + ")");
        }
        assertThat(queueAt(7)).isZero();
    }

    @Test
    void channelDigestPreservesAllLongLinksAcrossParts() {
        settings.setChannelEnabled(true);
        var deals = new java.util.ArrayList<Deal>();
        for (int n = 0; n < 12; n++) {
            deals.add(new Deal("SHEET", "d" + n, "CLIEN", "상품번호-" + n, "https://example.com/" + n + "a".repeat(1980),
                    "KRW", null, null, "", "", NOW.plusSeconds(n), false));
        }
        store.snapshot("SHEET", deals, NOW.plusMinutes(1), HotdealStore.State.NEW,
                new HotdealStore.Publication(false, false, true, false), null);
        assertThat(queueAt(12)).isEqualTo(2);
        var messages = jdbc.queryForList("SELECT message FROM MATTERMOST_OUTBOX", String.class);
        assertThat(messages).allSatisfy(message -> assertThat(message).hasSizeLessThanOrEqualTo(15000));
        assertThat(messages).anySatisfy(message -> assertThat(message).contains("상품번호-11", "1/2").doesNotContain("상품번호-0"));
        assertThat(messages).anySatisfy(message -> assertThat(message).contains("상품번호-0", "2/2"));
        assertThat(count("HOTDEAL_DELIVERY")).isEqualTo(12);
        assertThat(count("HOTDEAL_ITEM WHERE channel_pending")).isZero();
    }

    @Test
    void sameOfferUsesKnownOriginAndOtherLedgersThumbnailEvenWithSchedulerJitter() throws Exception {
        healthy();
        settings.setUjuEnabled(true);
        settings.setThumbnailsEnabled(true);
        settings.setPublishFallback(true);
        settings.setChannelEnabled(true);
        String item = deal(2).replace("새 상품 2 @channel", "우주딜 상품 2").replace("\"price\":null", "\"price\":3200");
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)), page(item, deal(1)));
        when(client.get(UJU_API, null)).thenReturn(uju(1), uju(2));
        String thumb = "https://cdn4.ppomppu.co.kr/zboard/prod.jpg";
        when(client.get(UJU_SITE, null)).thenReturn(response(200,
                "<a class='deal-thumb-link' href='/deal/2'><img src='" + thumb + "'></a>"));
        collector.collect(NOW.plusSeconds(4));
        collector.collect(NOW.plusMinutes(5).plusSeconds(1));
        assertThat(queueAt(7)).isOne();
        assertThat(count("HOTDEAL_DELIVERY")).isOne();
        assertThat(count("HOTDEAL_ITEM WHERE thumbnail_url IS NOT NULL")).isOne();
        assertThat(jdbc.queryForObject("SELECT message FROM MATTERMOST_OUTBOX", String.class))
                .contains("이미지", "![](" + thumb + " =56x56)", "우주딜 상품 2",
                        "[핫딜시트](https://hotdealsheet.com/deal/item-ppomppu-2) | [뽐뿌](" + DealSource.PPOMPPU.link("2") + ")")
                .doesNotContain("ujudeal.com/deal/2");
        assertThat(queueAt(12)).isZero();
        verify(client, times(2)).get(UJU_SITE, null);
    }

    @Test
    void missingThumbnailsDoNotBlockNewRowsOrCauseReposts() throws Exception {
        healthy();
        settings.setUjuEnabled(true);
        settings.setThumbnailsEnabled(true);
        settings.setPublishFallback(true);
        settings.setChannelEnabled(true);
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)));
        when(client.get(UJU_API, null)).thenReturn(uju(1), uju(2), uju(2));
        when(client.get(UJU_SITE, null)).thenReturn(response(502, ""), response(200, "<html/>"));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(5));
        assertThat(queueAt(7)).isOne();
        collector.collect(NOW.plusMinutes(10));
        assertThat(queueAt(12)).isZero();
        assertThat(store.state("UJU_IMAGES").failures()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT message FROM MATTERMOST_OUTBOX", String.class))
                .contains("우주딜 상품 2").doesNotContain("이미지", "![](");
        verify(client, times(2)).get(UJU_SITE, null);
    }

    @Test
    void burstOverThreeHundredIsAtomicAndOnlyTheDisplayNameIsShortened() {
        settings.setChannelEnabled(true);
        String common = "상품".repeat(20);
        var items = IntStream.range(0, 301)
                .mapToObj(i -> searchDeal("prod-" + i, common + "옵션" + i, NOW.minusHours(2), false)).toList();
        store.snapshot("SHEET", items, NOW, HotdealStore.State.NEW,
                new HotdealStore.Publication(false, false, true, true), null);
        tx.executeWithoutResult(status -> {
            assertThat(notifications.queue(NOW.plusMinutes(2))).isEqualTo(21);
            status.setRollbackOnly();
        });
        assertThat(count("HOTDEAL_DELIVERY")).isZero();
        assertThat(count("HOTDEAL_ITEM WHERE channel_pending")).isEqualTo(301);
        assertThat(count("HOTDEAL_ITEM WHERE dm_pending")).isZero();
        assertThat(queueAt(2)).isEqualTo(21);
        assertThat(count("HOTDEAL_DELIVERY")).isEqualTo(301);
        assertThat(count("HOTDEAL_ITEM WHERE channel_pending")).isZero();
        assertThat(count("HOTDEAL_ITEM WHERE title LIKE '%옵션300'")).isOne();
        assertThat(jdbc.queryForList("SELECT message FROM MATTERMOST_OUTBOX", String.class)).allSatisfy(
                text -> assertThat(text).contains("…](").doesNotContain("옵션"));
        assertThat(queueAt(7)).isZero();
    }

    @Test
    void delayedCrossLedgerDuplicatesAreSuppressedWithoutDroppingDifferentPrices() {
        settings.setChannelEnabled(true);
        settings.setPublishFallback(true);
        var original = new Deal("SHEET","deal-ppomppu-222","PPOMPPU","SSD 1TB","https://hotdealsheet.com/deal/222",
                "KRW", java.math.BigDecimal.TEN, null, "지마켓", "", NOW, false);
        store.snapshot("SHEET", List.of(original), NOW, HotdealStore.State.NEW,
                new HotdealStore.Publication(false, false, true, false), null);
        assertThat(queueAt(2)).isOne();
        var later = NOW.plusHours(3);
        var more = IntStream.of(10, 20).mapToObj(i -> new Deal("UJU", Integer.toString(i), "UJU", "SSD 1TB",
                "https://ujudeal.com/deal/" + i, "KRW", java.math.BigDecimal.valueOf(i), null, "G마켓", "", later, false)).toList();
        store.snapshot("UJU", more, later, HotdealStore.State.NEW,
                new HotdealStore.Publication(true, false, true, false), null);
        assertThat(queueAt(182)).isOne();
        assertThat(jdbc.queryForObject("SELECT message FROM MATTERMOST_OUTBOX WHERE category='hotdeal-fallback-digest'", String.class))
                .contains("20원").doesNotContain("10원");
        assertThat(count("HOTDEAL_DELIVERY")).isEqualTo(2);
    }

    @Test
    void cardSourcesWorkWithoutThumbnailsAndAppearInChannelSearchAndStatus() throws Exception {
        healthy();
        settings.setUjuOriginsEnabled(true);
        settings.setThumbnailsEnabled(false);
        settings.setUjuEnabled(true);
        settings.setPublishFallback(true);
        settings.setChannelEnabled(true);
        when(client.get(SHEET_API, null)).thenReturn(page(deal(1)));
        when(client.get(UJU_API, null)).thenReturn(uju(1), uju(2), uju(2));
        var card = response(200, """
                <article class="deal-card" data-id="2" data-source="뽐뿌">
                 <a class="deal-title-link" href="/deal/2">상품</a>
                 <a class="source" href="https://www.ppomppu.co.kr/zboard/view.php?id=ppomppu&amp;no=777">원글</a>
                </article>
                """);
        when(client.get(UJU_SITE, null)).thenReturn(card, card, response(502,""));
        collector.collect(NOW);
        collector.collect(NOW.plusMinutes(5));
        assertThat(queueAt(7)).isOne();
        assertThat(jdbc.queryForObject("SELECT message FROM MATTERMOST_OUTBOX", String.class))
                .contains("[우주딜 상품 2](https://ujudeal.com/deal/2)",
                        "[우주딜](https://ujudeal.com/deal/2) | [뽐뿌](" + DealSource.PPOMPPU.link("777") + ")").doesNotContain("미확인");
        collector.collect(NOW.plusMinutes(10));
        assertThat(queueAt(12)).isZero();
        assertThat(store.search(HotdealQuery.parse("우주딜,뽐뿌", false), NOW.plusMinutes(11)))
                .singleElement().satisfies(item -> assertThat(item.boardId()).isEqualTo("777"));
        assertThat(store.origins(NOW.plusMinutes(11))).contains(new HotdealStore.Origin("UJU","PPOMPPU",1));
        verify(client, times(3)).get(UJU_SITE, null);
    }

    @Test
    void lateResolutionIsTransactionalIdempotentAndDoesNotRearmPriorRows() {
        settings.setChannelEnabled(true);
        settings.setPublishFallback(true);
        var publish = new HotdealStore.Publication(true, false, true, false);
        var price = DealParser.uju(uju(2).text()).getFirst();
        var historic = DealParser.uju(uju(3).text()).getFirst();
        store.snapshot("UJU",List.of(price,historic),NOW,HotdealStore.State.NEW,publish,null);
        assertThat(queueAt(2)).isOne();
        String body = jdbc.queryForObject("SELECT message FROM MATTERMOST_OUTBOX", String.class);
        jdbc.update("UPDATE HOTDEAL_ITEM SET origin_url=? WHERE external_key='3'", DealSource.ARCALIVE.link("444"));
        var known = price.withOrigin(UjuOrigin.verified("쿠팡 골드박스","https://www.coupang.com/vp/products/3223"));
        var logger = (Logger) LoggerFactory.getLogger("second.operations.batch");
        var captured = new ListAppender<ILoggingEvent>();
        captured.start();
        logger.addAppender(captured);
        try {
            tx.executeWithoutResult(status -> {
                store.snapshot("UJU",List.of(known),NOW.plusMinutes(5),HotdealStore.State.NEW,publish,null);
                status.setRollbackOnly();
            });
            assertThat(captured.list).isEmpty();
            assertThat(count("HOTDEAL_ITEM WHERE source_site='UJU'")).isEqualTo(2);
            store.snapshot("UJU",List.of(known),NOW.plusMinutes(10),HotdealStore.State.NEW,publish,null);
            store.snapshot("UJU_RSS",List.of(price),NOW.plusMinutes(15),HotdealStore.State.NEW,publish,null);
            store.snapshot("UJU",List.of(price.withOrigin(UjuOrigin.fromUrl(DealSource.PPOMPPU.link("55")))),
                    NOW.plusMinutes(20),HotdealStore.State.NEW,publish,null);
            var logs = captured.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertThat(logs).filteredOn(s -> s.contains("result=RESOLVED")).hasSize(3);
            assertThat(String.join("\n",logs)).contains("site=UJU added=-2 first_ms=" + NOW.atZone(Deal.SEOUL).toInstant().toEpochMilli(),
                    "site=COUPANG_GOLD added=1", "site=ARCALIVE added=1",
                    "result=OBSERVED feed=UJU_RSS site=COUPANG_GOLD observed=1 added=0")
                    .doesNotContain("https:", "상품", "products/3223");
            assertThat(HotdealNotifications.results(store.search(HotdealQuery.parse("우주딜,쿠팡 골드박스",false),NOW.plusMinutes(21))))
                    .contains("[우주딜](https://ujudeal.com/deal/2) | [쿠팡 골드박스](https://www.coupang.com/vp/products/3223)");
            assertThat(store.search(HotdealQuery.parse("미확인",false),NOW.plusMinutes(21))).isEmpty();
            assertThat(queueAt(22)).isZero();
            assertThat(count("HOTDEAL_DELIVERY")).isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT message FROM MATTERMOST_OUTBOX", String.class)).isEqualTo(body);
        } finally {
            logger.detachAppender(captured);
            captured.stop();
        }
    }

    private Deal filter(String slug, String title, Integer price, String merchant) {
        return new Deal("SHEET", slug, "PPOMPPU", title, "https://hotdealsheet.com/deal/" + slug,
                "KRW", price == null ? null : java.math.BigDecimal.valueOf(price),
                java.math.BigDecimal.ZERO, merchant, "", NOW, false);
    }

    private Deal purchaseCard(int id, int post, int option) {
        var cards = UjuCards.parse("""
                <article class="deal-card" data-id="%1$d" data-source="뽐뿌">
                  <a class="deal-title-link" href="/deal/%1$d"></a>
                  <a class="source" href="https://www.ppomppu.co.kr/zboard/view.php?id=ppomppu&amp;no=%2$d"></a>
                  <a class="btn-buy" href="https://www.coupang.com/vp/products/7?tracking=private&amp;itemId=%3$d"></a>
                </article>
                """.formatted(id, post, option));
        return cards.enrich(DealParser.uju(uju(id).text()).getFirst(), true, false);
    }

    @Test
    void addingPurchaseColumnKeepsExistingLinksAndDeliveryHistoryWithoutInferringAnOption() throws Exception {
        settings.setChannelEnabled(true);
        settings.setPublishFallback(true);
        var pub = new HotdealStore.Publication(true, false, true, false);
        var peer = purchaseCard(3, 801, 44);
        store.snapshot("UJU", List.of(peer), NOW, HotdealStore.State.NEW, pub, null);
        jdbc.execute("ALTER TABLE HOTDEAL_ITEM DROP COLUMN purchase_url");
        // H2's MySQL mode covers the column addition, not MySQL's online DDL algorithm.
        var upgrade = new ClassPathResource("db/ddl/hotdeal_upgrade_purchase_url.sql");
        jdbc.execute(upgrade.getContentAsString(StandardCharsets.UTF_8).replace(", ALGORITHM=INSTANT", ""));
        var query = HotdealQuery.parse("우주딜", false);
        assertThat(store.search(query, NOW)).singleElement().satisfies(row -> {
            assertThat(row.purchaseUrl()).isNull();
            assertThat(row.productKey()).isEqualTo("coupang:7");
            assertThat(row.postKey()).isEqualTo(peer.postKey());
            assertThat(HotdealNotifications.results(List.of(row))).contains("[우주딜 상품 3](" + peer.link() + ")");
        });
        assertThat(queueAt(2)).isOne();
        store.snapshot("UJU", List.of(peer), NOW.plusMinutes(5), HotdealStore.State.NEW, pub, null);
        assertThat(store.search(query, NOW.plusMinutes(6)).getFirst().purchaseUrl()).isEqualTo(peer.purchaseUrl());
        assertThat(queueAt(7)).isZero();
        assertThat(count("HOTDEAL_DELIVERY")).isOne();
        assertThat(jdbc.queryForObject("SELECT message FROM MATTERMOST_OUTBOX", String.class))
                .contains("[우주딜 상품 3](" + peer.link() + ")").doesNotContain(peer.purchaseUrl());
    }

    @Test
    void reportsOnlyTheProductLinkInTheConfirmedChannelTable() {
        var logger = (Logger) LoggerFactory.getLogger("second.operations.batch");
        var captured = new ListAppender<ILoggingEvent>();
        captured.start();
        logger.addAppender(captured);
        try {
            var direct = purchaseCard(2, 701, 33);
            var fallback = filter("origin-ppomppu-702", "비공개 상품", 3200, "네이버");
            String table = HotdealNotifications.results(List.of(direct, fallback));
            HotdealEvents.confirmedLinks(table);
            HotdealEvents.confirmedLinks(table.replace("상품 |", "제목 |"));
            assertThat(captured.list).extracting(ILoggingEvent::getFormattedMessage).containsExactlyInAnyOrder(
                    "event=hotdeal_links job=sendHotdealJob result=SENT shop=NAVER items=1 direct=0",
                    "event=hotdeal_links job=sendHotdealJob result=SENT shop=OTHER items=1 direct=1");
        } finally {
            logger.detachAppender(captured);
            captured.stop();
        }
    }

    @Test
    void verifiedPurchaseFollowsTheSamePostIntoSearchChannelAndDmWithoutChangingDedup() {
        settings.setChannelEnabled(true);
        settings.setDmEnabled(true);
        settings.setPublishFallback(true);
        subscribe("상품", "새");
        var sheet = filter("sale-ppomppu-701", "새 상품", 3200, "몰");
        var peer = purchaseCard(2, 701, 33);
        String shop = "https://www.coupang.com/vp/products/7?itemId=33";
        store.snapshot("SHEET", List.of(sheet), NOW, HotdealStore.State.NEW,
                new HotdealStore.Publication(false, false, true, true), null);
        store.snapshot("UJU", List.of(peer), NOW, HotdealStore.State.NEW,
                new HotdealStore.Publication(true, false, true, true), null);
        assertThat(count("HOTDEAL_ITEM WHERE purchase_url IS NOT NULL")).isOne();
        assertThat(jdbc.queryForObject("SELECT purchase_url FROM HOTDEAL_ITEM WHERE provider='UJU'", String.class))
                .isEqualTo(shop);
        var results = store.search(HotdealQuery.parse("핫딜시트", false), NOW);
        assertThat(results).singleElement().satisfies(d -> {
            assertThat(d.link()).isEqualTo(sheet.link());
            assertThat(d.purchaseUrl()).isEqualTo(shop);
            assertThat(d.productKey()).isNull();
        });
        String primary = "[새 상품](" + shop + ")";
        assertThat(HotdealNotifications.results(results)).contains(primary);
        assertThat(queueAt(2)).isEqualTo(2);
        assertThat(count("HOTDEAL_DELIVERY")).isEqualTo(2);
        assertThat(count("HOTDEAL_DUPLICATE WHERE reason='POST'")).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT message FROM MATTERMOST_OUTBOX", String.class))
                .hasSize(2).allSatisfy(message -> assertThat(message).contains("](" + shop + ")",
                        "[뽐뿌](" + DealSource.PPOMPPU.link("701") + ")").doesNotContain("tracking", "private"));
        assertThat(jdbc.queryForObject("SELECT message FROM MATTERMOST_OUTBOX WHERE category='hotdeal-digest'", String.class))
                .contains(primary, "[핫딜시트](" + sheet.link() + ")");
        assertThat(queueAt(7)).isZero();
        verifyNoInteractions(messages, client);
    }

    @Test
    void differentPostPriceSellerOrConflictingOptionsNeverSupplyAnotherRowsLink() {
        var watch = new HotdealStore.Publication(false, false, false, false);
        var matches = filter("same-ppomppu-44", "상품", 3200, "몰");
        store.snapshot("SHEET", List.of(matches, filter("other-ppomppu-45", "상품", 3200, "몰"),
                filter("price-ppomppu-44", "상품", 4100, "몰"), filter("shop-ppomppu-44", "상품", 3200, "다른몰")),
                NOW, HotdealStore.State.NEW, watch, null);
        store.snapshot("UJU", List.of(purchaseCard(1, 44, 2)), NOW, HotdealStore.State.NEW, watch, null);
        var query = HotdealQuery.parse("핫딜시트", false);
        assertThat(store.search(query, NOW)).filteredOn(d -> d.purchaseUrl() != null).extracting(Deal::key)
                .containsExactly(matches.key());
        store.snapshot("UJU", List.of(purchaseCard(2, 44, 3)), NOW, HotdealStore.State.NEW, watch, null);
        assertThat(store.search(query, NOW)).allSatisfy(d -> assertThat(d.purchaseUrl()).isNull());
        assertThat(HotdealNotifications.results(store.search(query, NOW))).contains("[상품](" + matches.link() + ")");
        // Even identical links cannot establish a single seller when the cards disagree.
        jdbc.update("UPDATE HOTDEAL_ITEM SET purchase_url=?, merchant=? WHERE provider='UJU' AND external_key='2'",
                purchaseCard(1, 44, 2).purchaseUrl(), "다른몰");
        assertThat(store.search(query, NOW)).allSatisfy(d -> assertThat(d.purchaseUrl()).isNull());
    }

    @Test
    void laterCardCanEnrichAnExistingRowButCannotRearmItOrOverwriteItsOrigin() {
        settings.setChannelEnabled(true);
        settings.setPublishFallback(true);
        var pub = new HotdealStore.Publication(true, false, true, false);
        var initial = DealParser.uju(uju(3).text()).getFirst();
        store.snapshot("UJU", List.of(initial), NOW, HotdealStore.State.NEW, pub, null);
        assertThat(queueAt(2)).isOne();
        String original = jdbc.queryForObject("SELECT message FROM MATTERMOST_OUTBOX", String.class);
        var confirmed = purchaseCard(3, 801, 44);
        store.snapshot("UJU", List.of(confirmed), NOW.plusMinutes(5), HotdealStore.State.NEW, pub, null);
        store.snapshot("UJU_RSS", List.of(initial), NOW.plusMinutes(6), HotdealStore.State.NEW, pub, null);
        store.snapshot("UJU", List.of(initial), NOW.plusMinutes(7), HotdealStore.State.NEW, pub, null);
        var query = HotdealQuery.parse("우주딜", false);
        var row = store.search(query, NOW.plusMinutes(8)).getFirst();
        assertThat(HotdealNotifications.results(List.of(row))).contains("[우주딜 상품 3](" + confirmed.purchaseUrl() + ")",
                "[우주딜](https://ujudeal.com/deal/3)", "[뽐뿌](" + confirmed.originUrl() + ")");
        store.snapshot("UJU", List.of(purchaseCard(3, 802, 55)), NOW.plusMinutes(9), HotdealStore.State.NEW, pub, null);
        assertThat(store.search(query, NOW.plusMinutes(10))).singleElement().satisfies(d -> {
            assertThat(d.originUrl()).isEqualTo(confirmed.originUrl());
            assertThat(d.purchaseUrl()).isNull();
        });
        assertThat(queueAt(12)).isZero();
        assertThat(jdbc.queryForObject("SELECT message FROM MATTERMOST_OUTBOX", String.class)).isEqualTo(original);
    }

    @Test
    void independentPostIdsMissingTermsAndModelBoundariesCannotSuppressDistinctOffers() {
        Deal a = filter("a-ppomppu-301","필터 A1 2개",19900,"몰");
        Deal b = filter("b-ppomppu-302","필터 A1 2개",19900,"몰");
        Deal generic = filter("other","필터 A1 2개",19900,"몰");
        for (var other : List.of(b, filter("key","필터 A 12개",19900,"몰"),
                filter("unknown-seller","필터 A1 2개",19900,""),
                filter("unknown-price","필터 A1 2개",null,"몰"),
                filter("terms","필터 A1 2개 카드할인",19900,"몰"),
                filter("size","필터 A1 12개",19900,"몰"))) {
            assertThat(HotdealNotifications.same(a,other)).as(other.key()).isFalse();
            assertThat(HotdealNotifications.same(other,a)).isFalse();
        }
        assertThat(HotdealNotifications.same(generic.withProduct("naver:1"), a.withProduct("naver:2"))).isFalse();
        assertThat(HotdealNotifications.same(a.withProduct("naver:1"),
                filter("alt","필터 A1 12개",19900,"몰").withProduct("naver:1"))).isFalse();
        assertThat(HotdealNotifications.same(a, new Deal("UJU","99","PPOMPPU",a.title(),
                "https://ujudeal.com/deal/99","KRW",a.price(),a.shipping(),a.merchant(),"",NOW,false,null,
                DealSource.PPOMPPU.link("303")))).isFalse();
        assertThat(HotdealNotifications.same(filter("unpriced","특가",null,""), filter("unpriced2","특가",null,""))).isFalse();
        assertThat(HotdealNotifications.same(filter("cgv","[카카오 톡딜] CGV 싱글세트 (팝콘L 1개 + 탄산M 1개)",6000,"카카오"),
                filter("cgv2","CGV 싱글세트 (팝콘L 1개 + 탄산M 1개)",6000,"카카오"))).isTrue();
    }

    @Test
    void channelAndTwoPrivateTargetsKeepIndependentHistoryAndAuditOnlyTrueDuplicates() {
        settings.setChannelEnabled(true);
        settings.setDmEnabled(true);
        settings.setPublishFallback(true);
        var subs = new java.util.ArrayList<HotdealAlimEntity>();
        for (int i=0;i<2;i++) {
            for (String term : List.of("필터", "필터,뽐뿌")) {
                subs.add(HotdealAlimEntity.builder().target(MemberEnum.values()[i].getTarget()).keyword(term).build());
            }
        }
        when(rules.findBySendYn("n")).thenReturn(subs);
        store.snapshot("SHEET", List.of(filter("a-ppomppu-301","필터 A1 2개",10000,"몰"),
                filter("b-ppomppu-302","필터 A1 2개",10000,"몰"),
                filter("c","필터 A 12개",10000,"몰"),
                filter("unknown1","필터 모음",null,""),filter("unknown2","필터 모음",null,"")), NOW,
                HotdealStore.State.NEW,new HotdealStore.Publication(false,false,true,true),null);
        assertThat(queueAt(2)).isEqualTo(3);
        assertThat(count("HOTDEAL_DELIVERY")).isEqualTo(15);
        store.snapshot("UJU", List.of(new Deal("UJU","77","PPOMPPU","필터 수정",
                "https://ujudeal.com/deal/77","KRW",null,null,"","",NOW,false,null,
                DealSource.PPOMPPU.link("301"),"naver:123")),NOW.plusMinutes(5),HotdealStore.State.NEW,
                new HotdealStore.Publication(true,false,true,true),null);
        assertThat(queueAt(7)).isZero();
        assertThat(queueAt(12)).isZero();
        assertThat(count("HOTDEAL_DUPLICATE WHERE target='CHANNEL' AND reason='POST' AND item_id<>matched_item_id")).isOne();
        assertThat(count("HOTDEAL_DUPLICATE WHERE target='DM' AND reason='POST'")).isEqualTo(2);
        assertThat(count("HOTDEAL_ITEM WHERE product_key='naver:123'")).isOne();
        assertThat(count("HOTDEAL_ITEM WHERE channel_pending OR dm_pending")).isZero();
        assertThat(count("HOTDEAL_ITEM")).isEqualTo(6);
        assertThat(count("HOTDEAL_DELIVERY")).isEqualTo(15);
        verifyNoInteractions(messages);
    }

    @Test
    void aVerifiedPurchaseIdJoinsAcrossLedgerCopiesButCannotErasePackOrModelDifferences() {
        settings.setChannelEnabled(true);
        settings.setPublishFallback(true);
        String text = "오리온 다이제샌드 초코스프레드";
        var sheet = filter("snack-ppomppu-601",text+" x 12개",13600,"G마켓");
        var pub = new HotdealStore.Publication(false,false,true,false);
        var other = new HotdealStore.Publication(true,false,true,false);
        store.snapshot("SHEET", List.of(sheet), NOW, HotdealStore.State.NEW,pub,null);
        assertThat(queueAt(2)).isOne();
        var peer = new Deal("UJU","603","PPOMPPU",sheet.title(),"https://ujudeal.com/deal/603",
                "KRW",sheet.price(),sheet.shipping(),"G마켓","",NOW,false,null,DealSource.PPOMPPU.link("601"),
                "gmarket:3270408131");
        var next = new Deal("UJU","604","ARCALIVE","[지마켓] "+text+" 12개 (13,600원/무료)",
                "https://ujudeal.com/deal/604","KRW",sheet.price(),sheet.shipping(),"G마켓","",NOW,false,
                null,DealSource.ARCALIVE.link("923"),peer.productKey());
        assertThat(HotdealNotifications.same(sheet,next)).isFalse();
        store.snapshot("UJU",List.of(peer,next),NOW.plusMinutes(5),HotdealStore.State.NEW,other,null);
        assertThat(queueAt(7)).isZero();
        assertThat(count("HOTDEAL_DUPLICATE WHERE reason='PRODUCT'")).isOne();
        assertThat(count("HOTDEAL_DUPLICATE WHERE reason='POST'")).isOne();
        for (String variant : List.of(text+" 24개", text+" 12봉", text+" 바닐라 12개", text+" 12개 회원전용")) {
            assertThat(HotdealNotifications.same(peer,filter("alt",variant,13600,"G마켓")
                    .withProduct(peer.productKey()))).isFalse();
        }
        var changed = new Deal("UJU","605","PPOMPPU",sheet.title(),"https://ujudeal.com/deal/605",
                "KRW",sheet.price(),sheet.shipping(),"G마켓","",NOW,false,null,peer.originUrl(),"gmarket:999");
        store.snapshot("UJU",List.of(changed),NOW.plusMinutes(10),HotdealStore.State.NEW,other,null);
        assertThat(store.verifiedProducts()).doesNotContainKey(sheet.postKey());
    }

    @Test
    void priceEditsAndLaterCopiesNeverRearmTheSamePostEvenOutsideLooseComparisonWindow() {
        settings.setChannelEnabled(true);
        settings.setDmEnabled(true);
        settings.setPublishFallback(true);
        subscribe("필터","필터,뽐뿌");
        var pub = new HotdealStore.Publication(false,false,true,true);
        String slug = "original-ppomppu-301";
        store.snapshot("SHEET",List.of(filter(slug,"필터 1개",23910,"몰")),NOW,HotdealStore.State.NEW,pub,null);
        assertThat(queueAt(2)).isEqualTo(2);
        jdbc.update("UPDATE MATTERMOST_OUTBOX SET state='SENT',post_id='post'");
        store.snapshot("SHEET",List.of(filter(slug,"필터 1개",22900,"몰")),NOW.plusMinutes(5),
                HotdealStore.State.NEW,pub,null);
        assertThat(queueAt(7)).isZero();
        assertThat(store.search(HotdealQuery.parse("필터",false),NOW.plusMinutes(7)).getFirst().price())
                .isEqualByComparingTo("22900");
        assertThat(jdbc.queryForList("SELECT sent_price FROM HOTDEAL_DELIVERY",java.math.BigDecimal.class))
                .allSatisfy(p -> assertThat(p).isEqualByComparingTo("23910"));
        var later = NOW.plusHours(25);
        var delayed = new Deal("UJU","502","PPOMPPU","필터 수정","https://ujudeal.com/deal/502",
                "KRW",java.math.BigDecimal.valueOf(13000),java.math.BigDecimal.ZERO,"몰","",later,false,null,
                DealSource.PPOMPPU.link("301"));
        store.snapshot("UJU",List.of(delayed),later,HotdealStore.State.NEW,
                new HotdealStore.Publication(true,false,true,true),null);
        assertThat(queueAt(1502)).isZero();
        assertThat(count("HOTDEAL_DUPLICATE WHERE reason='POST'")).isEqualTo(2);
        assertThat(count("HOTDEAL_DELIVERY")).isEqualTo(2);
        assertThat(count("MATTERMOST_OUTBOX")).isEqualTo(2);
    }

    @Test
    void similarKeywordsOnlyAffectNewPrivateMatchesAndPreferAnExactRulePerRecipient() {
        settings.setDmEnabled(true);
        settings.setChannelEnabled(true);
        var first = MemberEnum.values()[0];
        var second = MemberEnum.values()[1];
        var subs = new java.util.ArrayList<HotdealAlimEntity>();
        for (var member : List.of(first, second)) {
            subs.add(HotdealAlimEntity.builder().target(member.getTarget()).keyword("갤럭시,S25").build());
        }
        for (String keyword : List.of("겔럭시,S25", "로지텍", "RTX5070")) {
            subs.add(HotdealAlimEntity.builder().target(first.getTarget()).keyword(keyword).build());
        }
        when(rules.findBySendYn("n")).thenReturn(subs);
        var live = new HotdealStore.Publication(false, false, true, true);
        var old = filter("old-ppomppu-180", "이전 겔럭시 S25", 10000, "몰");
        store.snapshot("SHEET", List.of(old), NOW.minusMinutes(10), HotdealStore.State.NEW,
                new HotdealStore.Publication(false, false, false, false), null);
        var phone = filter("new-ppomppu-181", "겔럭시 S25 자급제", 30000, "몰");
        store.snapshot("SHEET", List.of(old, phone,
                filter("other-ppomppu-182", "겔럭시 S250", 20000, "몰"),
                filter("alias-ppomppu-183", "Logitech MX Master", 15000, "몰"),
                filter("space-ppomppu-184", "RTX 5070", 50000, "몰")), NOW, HotdealStore.State.NEW, live, null);
        assertThat(queueAt(2)).isEqualTo(3);
        assertThat(count("HOTDEAL_DELIVERY")).isEqualTo(8); // 4 channel, 3 first recipient, 1 second
        String sql = "SELECT message FROM MATTERMOST_OUTBOX WHERE channel_id=?";
        assertThat(jdbc.queryForObject(sql, String.class, first.getDirectChannelId()))
                .contains("겔럭시,S25", "로지텍 · 별칭", "RTX5070 · 띄어쓰기")
                .containsOnlyOnce("겔럭시 S25 자급제").doesNotContain("유사 철자", "S250", "이전");
        assertThat(jdbc.queryForObject(sql, String.class, second.getDirectChannelId()))
                .contains("갤럭시,S25 · 유사 철자").containsOnlyOnce("겔럭시 S25 자급제")
                .doesNotContain("S250", "이전", "로지텍", "RTX");
        assertThat(jdbc.queryForObject(sql, String.class, HotdealDigest.CHANNEL))
                .contains("새 핫딜 4건", "겔럭시 S250").doesNotContain("유사 철자", "별칭", "갤럭시,S25");
        assertThat(store.search(HotdealQuery.parse("갤럭시", false), NOW.plusMinutes(3))).isEmpty();
        store.snapshot("SHEET", List.of(filter(phone.key(), "겔럭시 S25 자급제", 25000, "몰")),
                NOW.plusMinutes(5), HotdealStore.State.NEW, live, null);
        assertThat(queueAt(7)).isZero();
        assertThat(count("MATTERMOST_OUTBOX")).isEqualTo(3);
        verifyNoInteractions(messages, client);
    }

    private int queue() {
        return queueAt(22);
    }

    private int queueAt(int minutes) {
        return tx.execute(status -> notifications.queue(NOW.plusMinutes(minutes)));
    }

    private static Reply sheetRss(int id) {
        return new Reply(200, DealParserTest.rss("https://hotdealsheet.com/deal/item-ppomppu-" + id, "상품 " + id), null, null);
    }

    private static Reply uju(int id) {
        return response(200, """
                {"latest_deals":[{"id":%1$d,"title":"우주딜 상품 %1$d","mall":"몰","price_krw":3200,"shipping_krw":0,"total_krw":3200,
                "url":"https://ujudeal.com/deal/%1$d","observed_at":"2026-12-29T01:40:00Z"}]}
                """.formatted(id));
    }

    private static Reply range(int top, String next) {
        return pageAt(next, IntStream.range(0, 30).mapToObj(i -> deal(top - i)).toArray(String[]::new));
    }

    private static URI cursor(String value) {
        return URI.create(SHEET_API + "?cursor=" + value);
    }

    private static Reply pageAt(String next, String... items) {
        return response(200, "{\"deals\":[" + String.join(",", items) + "],\"nextCursor\":\"" + next + "\"}");
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private void subscribe(String first, String second) {
        String target = MemberEnum.values()[0].getTarget();
        when(rules.findBySendYn("n")).thenReturn(List.of(HotdealAlimEntity.builder().target(target).keyword(first).build(),
                HotdealAlimEntity.builder().target(target).keyword(second).build()));
    }

    private void healthy() throws Exception {
        when(client.get(SHEET_STATUS, null)).thenReturn(status(true));
    }

    static Reply status(boolean ok) {
        return response(ok ? 200 : 503, """
                {"checkedAt":"2026-12-29T01:40:00Z","ok":%s,"stale":%s,"sources":[],"staleAfterSeconds":900}
                """.formatted(ok, ok ? "[]" : "[\"ruliweb\"]"));
    }

    static Reply response(int status, String body) {
        return new Reply(status, body.getBytes(StandardCharsets.UTF_8), null, null);
    }

    private Reply direct(int key) {
        return new Reply(200, DealParserTest.rss("https://bbs.ruliweb.com/market/board/1020/read/" + key, "루리웹 상품"), null, null);
    }

    static String deal(int id) {
        return """
                {"slug":"item-ppomppu-%s","title":"새 상품 %s @channel","sourceSlug":"ppomppu","currency":"KRW",
                "sourceIsActive":true,"price":null,"shippingFee":0,"merchant":"몰","postedAt":1798507790000}
                """.formatted(id, id);
    }

    static Reply page(String... items) {
        return pageAt("x+/==&", items);
    }
}
