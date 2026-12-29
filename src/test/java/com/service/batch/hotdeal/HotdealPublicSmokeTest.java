package com.service.batch.hotdeal;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.io.IOException;
import java.net.URI;
import java.time.LocalDateTime;
import java.util.UUID;

import static com.service.batch.hotdeal.HotdealCollector.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Explicit opt-in. Isolated H2 only. No Spring context, post creation or authentication. */
@EnabledIfEnvironmentVariable(named = "HOTDEAL_PUBLIC_SMOKE", matches = "true")
class HotdealPublicSmokeTest {
    @Test
    void publishedFeedsParseWithTheProductionClient() throws Exception {
        try (var client = new HotdealClient()) {
            var sheet = client.get(SHEET_API, null);
            assertThat(sheet.status()).isEqualTo(200);
            var deals = DealParser.sheet(sheet.text()).deals();
            System.out.println("SHEET accepted=" + deals.size() + " sources=" + deals.stream().map(Deal::source).distinct().toList()
                    + " currencies=" + deals.stream().map(Deal::currency).distinct().toList());
            client.spaceRequests();
            var status = client.get(SHEET_STATUS, null);
            assertThat(status.status()).isIn(200, 503);
            System.out.println("STATUS " + DealParser.status(status.text(), LocalDateTime.now(Deal.SEOUL)));
            client.spaceRequests();
            var first = deals.getFirst();
            var uri = java.net.URI.create(SHEET_API + "/" + org.springframework.web.util.UriUtils.encode(
                    first.key(), java.nio.charset.StandardCharsets.UTF_8));
            var detail = client.get(uri, null);
            assertThat(detail.status()).isEqualTo(200);
            var verified = DealParser.detail(first, detail.text());
            System.out.println("DETAIL source=" + verified.source() + " original=" + !verified.link().equals(first.link())
                    + " expired=" + verified.expired());
            var uju = client.get(UJU_API, null);
            assertThat(uju.status()).isEqualTo(200);
            System.out.println("UJU accepted=" + DealParser.uju(uju.text()).size());
            client.spaceRequests();
            var site = client.get(UJU_SITE, null);
            assertThat(site.status()).isEqualTo(200);
            var cards = UjuCards.parse(site.text());
            var images = cards.thumbnails();
            var origins = DealParser.uju(uju.text()).stream().map(item -> cards.enrich(item, true, true))
                    .filter(item -> item.originUrl() != null).toList();
            assertThat(origins).isNotEmpty().allSatisfy(item -> assertThat(item.site()).isNotEqualTo("미확인"));
            System.out.println("UJU_ORIGINS matched=" + origins.size() + " sources="
                    + origins.stream().map(Deal::source).distinct().toList());
            long matched = DealParser.uju(uju.text()).stream().filter(item -> images.containsKey(item.key())).count();
            System.out.println("UJU_IMAGES matched=" + matched);
            assertThat(matched).isPositive();
            client.spaceRequests();
            var pricesRss = client.get(UJU_RSS, null);
            assertThat(pricesRss.status()).isEqualTo(200);
            System.out.println("UJU_RSS accepted=" + DealParser.rss("UJU", pricesRss.body()).size());
        }
    }

    @Test
    void directRssWhenPrimaryDenialIsSimulated() throws Exception {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:live-rss-" + UUID.randomUUID() + ";MODE=MySQL");
        try (var keepAlive = db.getConnection(); var client = new HotdealClient() {
            @Override
            public Reply get(URI uri, String etag) throws IOException {
                if (SHEET_API.equals(uri)) return new Reply(403, new byte[0], null, null);
                assertThat(uri.getHost()).isEqualTo("bbs.ruliweb.com");
                return super.get(uri, etag);
            }
        }) {
            new ResourceDatabasePopulator(new ClassPathResource("db/ddl/hotdeal_collection.sql")).execute(db);
            var settings = new HotdealSettings();
            settings.setEnabled(true);
            settings.setUjuEnabled(false);
            var store = new HotdealStore(db, new DataSourceTransactionManager(db));
            int collected = new HotdealCollector(settings, store, client).collect();
            assertThat(store.state("SHEET").result()).isEqualTo("DENIED");
            assertThat(store.state("RULIWEB").result()).isEqualTo("OK");
            var jdbc = new JdbcTemplate(db);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM HOTDEAL_ITEM WHERE provider='RULIWEB'", Integer.class))
                    .isEqualTo(collected).isPositive();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM HOTDEAL_DELIVERY", Integer.class)).isZero();
            System.out.println("RULIWEB persisted=" + collected + " deliveries=0");
        }
    }
}
