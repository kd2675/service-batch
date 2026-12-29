package com.service.batch.hotdeal;

import com.service.batch.utils.MattermostUtil;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.time.LocalDateTime;
import java.util.UUID;

import static com.service.batch.hotdeal.HotdealDigest.*;
import static com.service.batch.utils.MattermostUtil.Removal.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class HotdealRetentionTest {
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 29, 16, 37);
    private final HotdealSettings settings = new HotdealSettings();
    private final MattermostUtil api = mock(MattermostUtil.class);
    private HotdealRetention retention;
    private HotdealStore store;
    private JdbcTemplate jdbc;
    private long sequence;

    @BeforeEach
    void setup() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:retention-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/ddl/hotdeal_collection.sql"),
                new ClassPathResource("db/ddl/mattermost_outbox.sql")).execute(db);
        jdbc = new JdbcTemplate(db);
        store = new HotdealStore(db, new DataSourceTransactionManager(db));
        settings.setEnabled(true);
        retention = new HotdealRetention(settings, store, api);
    }

    private void put(String id, String channel, String category, String state, LocalDateTime time, boolean recorded) {
        jdbc.update("""
                INSERT INTO MATTERMOST_OUTBOX(id,channel_id,category,state,post_id,message,created_at,not_before)
                VALUES (?,?,?,?,?,'digest',?,?)
                """, id, channel, category, state, id, time, time);
        if (recorded) jdbc.update("INSERT INTO HOTDEAL_DELIVERY(item_id,channel_id,outbox_id,created_at) VALUES (?,?,?,?)",
                ++sequence, channel, id, time);
    }

    @Test
    void onlyNewReservedChannelSummariesAreEligibleForRemovalAndFifteenDayPruning() {
        var old = NOW.minusHours(25);
        put("old", CHANNEL, "hotdeal", "SENT", old, true);
        put("feed", CHANNEL, "hotdeal-feed", "SENT", old, true);
        put("dm", "private", "hotdeal-feed-dm", "SENT", old, true);
        put("other", "other", PRIMARY, "SENT", old, true);
        put("review", CHANNEL, PRIMARY, "REVIEW", old, true);
        put("no-reservation", CHANNEL, PRIMARY, "SENT", old, false);
        put("new", CHANNEL, PRIMARY, "SENT", NOW.minusHours(24).plusSeconds(1), true);
        put("ok", CHANNEL, PRIMARY, "SENT", old, true);
        put("keep", CHANNEL, FALLBACK, "SENT", old, true);
        put("gone", CHANNEL, PRIMARY, "SENT", old, true);
        assertThat(store.dueCount(NOW.minusHours(24))).isEqualTo(3);
        assertThat(retention.run(NOW)).isZero();
        verifyNoInteractions(api);
        settings.setRemovePostsEnabled(true);
        when(api.removeHotdealDigest(eq("ok"), eq("digest"), anyLong(), anyLong())).thenReturn(REMOVED);
        when(api.removeHotdealDigest(eq("keep"), eq("digest"), anyLong(), anyLong())).thenReturn(PROTECTED);
        when(api.removeHotdealDigest(eq("gone"), eq("digest"), anyLong(), anyLong())).thenReturn(MISSING);
        assertThat(retention.run(NOW)).isOne();
        assertThat(retention.run(NOW)).isZero();
        verify(api, times(3)).removeHotdealDigest(anyString(), anyString(), anyLong(), anyLong());
        assertThat(store.dueCount(NOW.minusHours(24).plusSeconds(1))).isOne();
        assertThat(jdbc.queryForList("SELECT state FROM MATTERMOST_OUTBOX WHERE id IN ('ok','keep','gone')", String.class))
                .containsExactlyInAnyOrder("REMOVED","PROTECTED","MISSING");
        store.cleanupDigests(NOW.plusDays(14));
        assertThat(jdbc.queryForList("SELECT id FROM MATTERMOST_OUTBOX", String.class))
                .containsExactlyInAnyOrder("old","feed","dm","other","review","no-reservation","new");
    }

    @Test
    void disabledOrUnconfirmedRemovalNeverMarksAPostAsRemovedAndExpiredLeaseIsRechecked() {
        put("one", CHANNEL, PRIMARY, "SENT", NOW.minusDays(2), true);
        settings.setRemovePostsEnabled(true);
        settings.setEnabled(false);
        assertThat(retention.run(NOW)).isZero();
        verifyNoInteractions(api);
        settings.setEnabled(true);
        when(api.removeHotdealDigest(anyString(),anyString(),anyLong(),anyLong()))
                .thenThrow(new IllegalStateException("lost response")).thenReturn(MISSING);
        assertThatThrownBy(() -> retention.run(NOW)).isInstanceOf(IllegalStateException.class);
        assertThat(retention.run(NOW)).isZero();
        assertThat(jdbc.queryForObject("SELECT state FROM MATTERMOST_OUTBOX",String.class)).isEqualTo("REMOVING");
        jdbc.update("UPDATE MATTERMOST_OUTBOX SET lease_until=TIMESTAMPADD(MINUTE,-1,CURRENT_TIMESTAMP)");
        assertThat(retention.run(NOW)).isZero();
        verify(api, times(2)).removeHotdealDigest(anyString(),anyString(),anyLong(),anyLong());
        assertThat(jdbc.queryForObject("SELECT state FROM MATTERMOST_OUTBOX",String.class)).isEqualTo("MISSING");
    }

    @Test
    void oneUnverifiableThreadDoesNotStarveLaterPosts() {
        settings.setRemovePostsEnabled(true);
        put("bad", CHANNEL, PRIMARY, "SENT", NOW.minusHours(26), true);
        put("good", CHANNEL, PRIMARY, "SENT", NOW.minusHours(25), true);
        when(api.removeHotdealDigest(eq("bad"),anyString(),anyLong(),anyLong())).thenThrow(new IllegalStateException());
        when(api.removeHotdealDigest(eq("good"),anyString(),anyLong(),anyLong())).thenReturn(REMOVED);
        assertThatThrownBy(() -> retention.run(NOW)).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT state FROM MATTERMOST_OUTBOX WHERE id='good'", String.class)).isEqualTo("REMOVED");
        assertThat(jdbc.queryForObject("SELECT state FROM MATTERMOST_OUTBOX WHERE id='bad'", String.class)).isEqualTo("REMOVING");
    }

    @Test
    void batchIsBoundedAndLeasesCannotBeTakenTwice() {
        settings.setRemovePostsEnabled(true);
        for (int i = 0; i < 9; i++) put("id" + i, CHANNEL, PRIMARY, "SENT", NOW.minusHours(30), true);
        var first = store.duePosts(NOW).getFirst();
        assertThat(store.claimRemoval(first)).isTrue();
        assertThat(store.claimRemoval(first)).isFalse();
        when(api.removeHotdealDigest(anyString(),anyString(),anyLong(),anyLong())).thenReturn(REMOVED);
        assertThat(retention.run(NOW)).isEqualTo(6);
        assertThat(store.dueCount(NOW.minusHours(24))).isEqualTo(2);
    }
}
