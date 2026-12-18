package com.service.batch.service.market.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.service.batch.database.batch.MySqlNamedLock;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

import static com.service.batch.service.webhook.api.vo.WebhookEnum.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class FlowCollectorTest {
    private static final LocalDate DAY = LocalDate.of(2026, 1, 6);
    private static final LocalDate PRIOR = DAY.minusDays(1);
    private static final Clock EVENING = at(DAY, 20);
    private static final Clock MORNING = at(DAY.plusDays(1), 6);
    private static final String STOCK = "005930";
    private static final Map<String, String> MEMBERS = Map.of(STOCK, "테스트");
    private static final ObjectMapper JSON = new ObjectMapper();
    private final List<String> calls = new ArrayList<>();
    private final List<Long> sleeps = new ArrayList<>();
    private final Queue<KisHttp.Reply> replies = new ArrayDeque<>();
    private final KisHttp http = mock(KisHttp.class);
    private final KisSettings settings = new KisSettings("app", "secret", 2500, 2);
    private JdbcDataSource db;
    private JdbcTemplate sql;
    private FlowStore store;
    private FlowWorkStore work;
    private FlowCollector collector;

    private static Clock at(LocalDate day, int hour) {
        var zone = ZoneId.of("Asia/Seoul");
        return Clock.fixed(day.atTime(hour, 0).atZone(zone).toInstant(), zone);
    }

    private static JsonNode parse(String json) {
        try {
            return JSON.readTree(json);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static KisHttp.Reply ok(String fields) {
        return new KisHttp.Reply(200, parse("{\"rt_cd\":\"0\"," + fields + "}"), "");
    }

    private static final String AUTH = "\"access_token\":\"stub\",\"expires_in\":86400";
    private static final String INDEX = """
            "output2":[{"stck_bsop_date":"20260106","bstp_nmix_prpr":"2501.00"},
            {"stck_bsop_date":"20260105","bstp_nmix_prpr":"2500.00"},
            {"stck_bsop_date":"20260102","bstp_nmix_prpr":"2400.00"}]
            """;
    private static final String ROW = """
            {"stck_bsop_date":"20260106","acml_vol":"7000000","acml_tr_pbmn":"70000",
             "stck_lwpr":"9000","stck_hgpr":"12000","prsn_ntby_tr_pbmn":"+3500",
             "frgn_ntby_tr_pbmn":"-2000","orgn_ntby_tr_pbmn":"-1500","fund_ntby_tr_pbmn":"-100",
             "pe_fund_ntby_tr_pbmn":"150"}
            """;
    private static final String FLOW = "\"output2\":[" + ROW + "," + ROW.replace("20260106", "20260105") + "]";
    private static final String PRICES = """
            "output1":{"stck_shrn_iscd":"005930"},"output2":[
            {"stck_bsop_date":"20260106","stck_clpr":"11000","acml_tr_pbmn":"70000000000"},
            {"stck_bsop_date":"20260105","stck_clpr":"10000","acml_tr_pbmn":"70000000000"},
            {"stck_bsop_date":"20260102","stck_clpr":"9000","acml_tr_pbmn":"70000000000"}]
            """;

    private static byte[] master(LocalDate day, String... codes) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var out = new ZipOutputStream(bytes)) {
            var entry = new ZipEntry("kospi_code.mst");
            entry.setTimeLocal(day.atTime(7,30));
            out.putNextEntry(entry);
            for (String code : codes) {
                var suffix = new StringBuilder("ST1" + " ".repeat(224));
                suffix.setCharAt(60, code.equals("000001") ? 'Y' : 'N');
                suffix.setCharAt(158, code.equals("005935") ? '1' : '0');
                String row = code + "   KR7005930003테스트  " + suffix + "\r\n";
                out.write(row.getBytes(Charset.forName("MS949")));
            }
        }
        return bytes.toByteArray();
    }

    @BeforeEach
    void setUp() throws Exception {
        db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        sql = new JdbcTemplate(db);
        new ResourceDatabasePopulator(new ClassPathResource("db/ddl/stock_flow.sql")).execute(db);
        store = new FlowStore(db);
        work = new FlowWorkStore(db, store);
        collector = new FlowCollector(store, work, settings, http, null);
        when(http.master()).thenAnswer(inv -> master(DAY,STOCK,"005935","000001"));
        when(http.request(any(), anyMap(), any(), anyString())).thenAnswer(call -> {
            KisHttp.Api tr = call.getArgument(0);
            Map<String,String> input = call.getArgument(1);
            calls.add(tr.name());
            assertThat((String) call.getArgument(3)).isEqualTo(tr == KisHttp.Api.TOKEN ? "" : "stub");
            assertThat(input).doesNotContainKeys("appkey","appsecret");
            if (tr == KisHttp.Api.FLOW) assertThat(input).containsEntry("FID_COND_MRKT_DIV_CODE","J")
                    .containsEntry("FID_ORG_ADJ_PRC","0").containsEntry("FID_ETC_CLS_CODE","1");
            if (tr == KisHttp.Api.PRICE) assertThat(input).containsEntry("FID_ORG_ADJ_PRC","0");
            if (!replies.isEmpty()) return replies.remove();
            return switch (tr) {
                case TOKEN -> ok(AUTH);
                case INDEX -> ok(INDEX);
                case FLOW -> ok(FLOW);
                case PRICE -> ok(PRICES.replace(STOCK, input.get("FID_INPUT_ISCD")));
            };
        });
    }

    private void run(Clock clock) {
        collector.run(clock, sleeps::add, () -> {});
    }

    private int used(LocalDate day) {
        return sql.queryForObject("SELECT used_calls FROM STOCK_FLOW_QUOTA WHERE kst_day=?", Integer.class, day);
    }

    @Test
    void composeVariablesCreateCollectorAndReportOnTheSameMaster() {
        var env = new SystemEnvironmentPropertySource("service-batch.env", Map.of(
                "KIS_APPKEY", "app", "KIS_APPSECRET", "secret",
                "STOCK_FLOW_DAILY_BUDGET", "2100", "STOCK_FLOW_CHANNELS", "bot"));
        new ApplicationContextRunner()
                .withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(env))
                .withBean("crawlingMasterDatasource", JdbcDataSource.class, () -> db)
                .withBean(MySqlNamedLock.class, () -> mock(MySqlNamedLock.class))
                .withUserConfiguration(KisHttp.class, KisSettings.class, FlowStore.class, FlowWorkStore.class,
                        FlowCollector.class, FlowReport.class)
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(FlowCollector.class);
                    assertThat(ctx.getBean(KisSettings.class).dailyBudget).isEqualTo(2100);
                    var report = ctx.getBean(FlowReport.class);
                    assertThat(report.render(COMMAND_210, "", "bob")).contains("이 채널");
                    assertThat(report.render(COMMAND_210, "", "bot")).contains("아직 확정");
                });
    }

    @Test
    void endToEndPersonalCollectionConvertsUnitsAndDoesNotRefetchCompletedDay() {
        run(at(DAY, 19));
        assertThat(calls).isEmpty();
        run(EVENING);
        run(EVENING);
        run(MORNING);
        assertThat(calls).containsExactly("TOKEN","INDEX","FLOW","PRICE");
        assertThat(used(DAY)).isEqualTo(4);
        assertThat(work.plans(DAY)).isEmpty();
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM STOCK_FLOW_STAGE", Integer.class)).isZero();
        assertThat(store.days().getFirst().index()).isEqualTo(2501);
        var reports = new FlowReport(store, settings, null, "bot,bob");
        assertThat(reports.render(COMMAND_210, "", "bot")).contains("2026-01-06","테스트","+35","+10.00%");
        assertThat(reports.render(COMMAND_215, STOCK, "bob")).contains("-20","-15","-1","+1.50");
    }

    @Test
    void normalizesKisExampleWithWonTurnoverAndMillionWonNetFlows() {
        work.prepare(DAY, 1, MEMBERS);
        String fields = """
                "output2":[{"stck_bsop_date":"20260106","acml_vol":"11354253","acml_tr_pbmn":"808470078650",
                "stck_lwpr":"70800","stck_hgpr":"72100","prsn_ntby_tr_pbmn":"120110",
                "frgn_ntby_tr_pbmn":"-144363","orgn_ntby_tr_pbmn":"-40903",
                "fund_ntby_tr_pbmn":"-8301","pe_fund_ntby_tr_pbmn":"-8887"}]
                """;
        replies.addAll(List.of(ok(AUTH), ok(INDEX), ok(fields),
                ok(PRICES.replace("70000000000","808470078650").replace("11000","71000"))));
        run(EVENING);
        var stock = store.entries(1,1).getFirst().stock();
        assertThat(stock.turnover()).isEqualTo(808470078650L);
        assertThat(stock.retail()).isEqualTo(120110000000L);
        assertThat(stock.pension()).isEqualTo(-8301000000L);
        assertThat(stock.privateFund()).isEqualTo(-8887000000L);
        assertThat(store.days().getFirst().source()).isEqualTo("kis");
        var report = new FlowReport(store,settings,null,"bot");
        assertThat(report.render(COMMAND_215, STOCK, "bot")).contains("기금(한투)", "+1,201.10", "-83.01", "-88.87");
    }

    @Test
    void blocksIncorrectTurnoverUnitBeforePublishing() {
        work.prepare(DAY, 1, MEMBERS);
        replies.addAll(List.of(ok(AUTH), ok(INDEX), ok(FLOW), ok(PRICES.replace("70000000000","70000"))));
        assertThatThrownBy(() -> run(EVENING)).hasMessageContaining("bounds");
        replies.addAll(List.of(ok(INDEX), ok(FLOW), ok(PRICES.replace("70000000000","71000000000"))));
        assertThatThrownBy(() -> run(EVENING)).hasMessageContaining("turnover mismatch");
        assertThat(store.days()).isEmpty();
    }

    @Test
    void oldHistoryCannotBeRelabeledAsKis() {
        var stock = new FlowSnapshot.Stock(STOCK, "테스트", BigDecimal.ONE, 10, 1, 0, 0, 0, 0);
        store.save(new FlowSnapshot(PRIOR, PRIOR.minusDays(3), "KOSPI", "KRX", "legacy", 1,
                true, 1, BigDecimal.TEN, List.of(stock)), "test");
        assertThatThrownBy(() -> run(EVENING)).hasMessageContaining("another provider");
        assertThat(calls).isEmpty();
        assertThat(new FlowReport(store,settings,null,"bot").render(COMMAND_213, "", "bot"))
                .contains("출처").doesNotContain("테스트");
    }

    @Test
    void expiredTokenIsRenewedOnceAndRetriedAgainstTheSharedQuota() {
        work.prepare(DAY, 1, MEMBERS);
        replies.addAll(List.of(ok(AUTH), new KisHttp.Reply(401, null, ""), ok(AUTH)));
        run(EVENING);
        assertThat(calls).containsExactly("TOKEN", "INDEX", "TOKEN", "INDEX", "FLOW", "PRICE");
        assertThat(used(DAY)).isEqualTo(6);
    }

    @Test
    void pagesByTheLastInvestorDateAndRejectsRepeatedData() {
        work.prepare(PRIOR, 1, MEMBERS);
        work.prepare(DAY, 1, MEMBERS);
        var one = ok("\"output2\":[" + ROW + "]");
        replies.addAll(List.of(ok(AUTH), ok(INDEX), one, one));
        assertThatThrownBy(() -> run(EVENING)).hasMessageContaining("order");
        assertThat(store.days()).isEmpty();
        calls.clear();
        replies.addAll(List.of(ok(INDEX), one, ok("\"output2\":[" + ROW.replace("20260106","20260105") + "]")));
        run(EVENING);
        assertThat(calls).containsExactly("INDEX","FLOW","FLOW","PRICE");
        assertThat(store.days()).hasSize(2);
    }

    @Test
    void nextWorkerResumesOnlyMissingCodesWithOriginalMasterAndNewKstBudget() {
        work.prepare(DAY, 1, Map.of(STOCK, "테스트", "123456", "나머지"));
        collector = new FlowCollector(store, work, new KisSettings("app","secret",4,2), http, null);
        assertThatThrownBy(() -> run(EVENING)).hasMessageContaining("daily budget");
        assertThat(store.days()).isEmpty();
        assertThat(used(DAY)).isEqualTo(4);
        assertThatThrownBy(() -> run(EVENING)).hasMessageContaining("daily budget");
        calls.clear();
        collector = new FlowCollector(store, new FlowWorkStore(db, store), settings, http, null);
        run(MORNING);
        assertThat(calls).containsExactly("TOKEN","INDEX","FLOW","PRICE");
        assertThat(used(DAY.plusDays(1))).isEqualTo(4);
        assertThat(store.entries(1,1)).hasSize(2);
    }

    @Test
    void backfillReusesSeriesAndSupportsNewerRevisionsOnly() {
        work.prepare(PRIOR, 1, MEMBERS);
        work.prepare(DAY, 1, MEMBERS);
        run(EVENING);
        assertThat(calls).containsExactly("TOKEN","INDEX","FLOW","PRICE");
        assertThat(store.days()).extracting(FlowStore.Day::date).containsExactly(DAY, PRIOR);
        work.prepare(DAY, 2, MEMBERS);
        run(EVENING);
        assertThat(store.days().getFirst().revision()).isEqualTo(2);
        work.prepare(DAY, 2, MEMBERS);
        assertThatThrownBy(() -> run(EVENING)).hasMessageContaining("newer revision");
    }

    @Test
    void failureDuringCleanupRollsBackPublicationAndCanRetryWithoutRefetchingStocks() {
        sql.execute("CREATE TABLE HOLD_PLAN (trade_day DATE REFERENCES STOCK_FLOW_PLAN(trade_day))");
        work.prepare(DAY, 1, MEMBERS);
        sql.update("INSERT INTO HOLD_PLAN (trade_day) VALUES (?)", DAY);
        assertThatThrownBy(() -> run(EVENING)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(store.days()).isEmpty();
        assertThat(work.plans(DAY)).hasSize(1);
        assertThat(sql.queryForObject("SELECT COUNT(turnover) FROM STOCK_FLOW_STAGE", Integer.class)).isOne();
        sql.update("DELETE FROM HOLD_PLAN");
        calls.clear();
        run(MORNING);
        assertThat(calls).containsExactly("INDEX");
        assertThat(store.days()).hasSize(1);
        assertThat(work.plans(DAY)).isEmpty();
    }

    @Test
    void missingSessionIsDetectedBeforePerStockRequests() {
        var older = LocalDate.of(2026, 1, 2);
        var stock = new FlowSnapshot.Stock(STOCK, "테스트", BigDecimal.ONE, 10, 1, 0, 0, 0, 0);
        store.save(new FlowSnapshot(older, older.minusDays(2), "KOSPI", "KRX", "kis", 1,
                true, 1, BigDecimal.TEN, List.of(stock)), "test");
        assertThatThrownBy(() -> run(EVENING)).hasMessageContaining("2026-01-05");
        assertThat(calls).containsExactly("TOKEN","INDEX");
        assertThat(work.plans(DAY)).hasSize(1);
        work.prepare(PRIOR, 1, MEMBERS);
        run(EVENING);
        assertThat(store.days()).extracting(FlowStore.Day::date).containsExactly(DAY, PRIOR, older);
    }

    @Test
    void changedIndexOrMembersCannotMixWithAnInterruptedRun() {
        work.prepare(DAY, 1, MEMBERS);
        work.pending(work.plans(DAY).getFirst(), PRIOR, BigDecimal.TEN);
        assertThatThrownBy(() -> run(EVENING)).hasMessageContaining("checkpoint changed");
        sql.update("UPDATE STOCK_FLOW_PLAN SET index_close=2501");
        sql.update("UPDATE STOCK_FLOW_STAGE SET stock_name='변경'");
        assertThatThrownBy(() -> run(EVENING)).hasMessageContaining("checkpoint changed");
        assertThat(store.days()).isEmpty();
    }

    @Test
    void refusesMissingPriceOrWrongChartAndNeverPublishesPartialCorrection() {
        run(EVENING);
        work.prepare(DAY, 2, MEMBERS);
        for (String price : List.of(PRICES.replace(STOCK,"000660"), PRICES.replace("20260106","20260108"),
                "\"output2\":[]")) {
            replies.addAll(List.of(ok(INDEX),ok(FLOW),ok(price)));
            assertThatThrownBy(() -> run(EVENING)).isInstanceOf(IllegalStateException.class);
            assertThat(store.days().getFirst().revision()).isEqualTo(1);
        }
    }

    @Test
    void zeroPreviousPriceDoesNotInventAReturn() {
        work.prepare(DAY, 1, MEMBERS);
        replies.addAll(List.of(ok(AUTH),ok(INDEX),ok(FLOW),ok(PRICES.replace("10000","0"))));
        run(EVENING);
        assertThat(store.entries(1,1).getFirst().stock().priceRatio()).isNull();
    }

    @Test
    void retriesRateLimitedBodiesAndThrottledResponsesAndCountsEveryRequest() {
        replies.add(new KisHttp.Reply(429, null, "3"));
        replies.add(new KisHttp.Reply(503, null, ""));
        replies.add(ok(AUTH));
        replies.add(new KisHttp.Reply(200, parse("{\"rt_cd\":\"1\",\"msg_cd\":\"EGW00201\"}"), ""));
        run(EVENING);
        assertThat(sleeps).containsSubsequence(3000L,2000L,1000L);
        assertThat(used(DAY)).isEqualTo(7);
    }

    @Test
    void invalidOrStaleUniverseCannotCreateWork() throws Exception {
        when(http.master()).thenReturn(master(PRIOR, STOCK), master(DAY, STOCK, STOCK), new byte[]{1});
        for (int n = 0; n < 3; n++) {
            assertThatThrownBy(() -> run(EVENING)).isInstanceOf(IllegalStateException.class);
            assertThat(work.plans(DAY)).isEmpty();
        }
        assertThat(KisMaster.read(master(DAY,"0120G0","005935","000001"),DAY)).containsOnlyKeys("0120G0");
    }

    @Test
    void holidaysDoNotCreateAnArtificialSession() {
        replies.add(ok(AUTH));
        replies.add(ok("\"output2\":[{\"stck_bsop_date\":\"20260105\",\"bstp_nmix_prpr\":\"2500\"}]"));
        run(EVENING);
        assertThat(store.days()).isEmpty();
        assertThat(calls).containsExactly("TOKEN","INDEX");
    }

    @Test
    void refusesInvalidAmountsInvalidDatesOrNonDescendingSeries() {
        work.prepare(PRIOR, 1, MEMBERS);
        work.prepare(DAY, 1, MEMBERS);
        for (String flow : List.of(FLOW.replace("+3500","1.2"), FLOW.replace("+3500","70001"),
                FLOW.replace("20260106","20260230"), FLOW.replace("20260105","20260106"))) {
            if (calls.isEmpty()) replies.add(ok(AUTH));
            replies.addAll(List.of(ok(INDEX),ok(flow)));
            assertThatThrownBy(() -> run(EVENING)).isInstanceOf(RuntimeException.class);
            assertThat(store.days()).isEmpty();
        }
    }

    @Test
    void noRequestWithoutCredentialsOrWhenAnotherWorkerHasTheLock() throws Exception {
        var lock = mock(MySqlNamedLock.class);
        new FlowCollector(store, work, settings, http, lock).collect();
        verify(lock).runChecked(eq("service-batch:stock-flow"),any());
        assertThatThrownBy(() -> new FlowCollector(store,work,new KisSettings("","",10,2),http,lock).collect())
                .hasMessageContaining("credentials");
        assertThatThrownBy(() -> new KisSettings("app","",10,2)).isInstanceOf(IllegalArgumentException.class);
        assertThat(calls).isEmpty();
    }
}
