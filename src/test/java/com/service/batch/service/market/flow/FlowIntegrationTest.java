package com.service.batch.service.market.flow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.service.batch.service.webhook.api.act.WebhookCTR;
import com.service.batch.service.webhook.api.biz.WebhookSVCImpl;
import com.service.batch.service.webhook.api.dto.WebhookDTO;
import com.service.batch.service.webhook.api.vo.WebhookEnum;
import com.service.batch.utils.MattermostResetState;
import com.service.batch.utils.MattermostUtilImpl;
import com.service.batch.utils.enums.ChannelEnum;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static com.service.batch.service.webhook.api.vo.WebhookEnum.*;

class FlowIntegrationTest {
    private static final ObjectMapper MAPPER = JsonMapper.builder().addModule(new JavaTimeModule()).build();
    private static final LocalDate START = LocalDate.of(2025, 1, 2);
    private static final long EOK = 100_000_000L;
    private FlowStore store;
    private FlowReport reports;

    @BeforeEach
    void setup() {
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/ddl/stock_flow.sql")).execute(db);
        store = new FlowStore(db);
        reports = new FlowReport(store, null, true, "bot");
    }

    private static FlowSnapshot.Stock stock(String code, String name, String ratio, long amount) {
        return new FlowSnapshot.Stock(code, name, ratio == null ? null : new BigDecimal(ratio),
                10000 * EOK, amount, -amount, amount / 2, amount / 4, -amount / 4);
    }

    private static LocalDate date(int i) {
        return START.plusDays(i + 2L * Math.floorDiv(i + 3, 5));
    }

    private FlowSnapshot day(int i, List<FlowSnapshot.Stock> stocks) {
        return new FlowSnapshot(date(i), date(i - 1), "KOSPI", "KRX", "kis", 1, true,
                stocks.size(), BigDecimal.valueOf(1000), stocks);
    }

    private void add(int i, FlowSnapshot.Stock... stocks) {
        var d = day(i, List.of(stocks));
        d.validate(date(500));
        store.save(d, "test");
    }

    @Test
    void webhookRoutesAllExamplesThroughTheActualFormatterAndConfirmsOnlyTheDestinationChannel() {
        for (int day = 0; day <= 20; day++) {
            long units = (day == 20 ? 300 : day % 2 + 1) * EOK;
            add(day, stock("005930", "삼성전자", "1.01", units),
                    stock("000660", "SK하이닉스", "0.97", -units));
        }
        var http = new RestTemplate();
        var server = MockRestServiceServer.bindTo(http).build();
        var mattermost = new MattermostUtilImpl(http, null, mock(MattermostResetState.class),
                "https://mattermost.invalid", "fake-token");
        var commands = new WebhookSVCImpl(mattermost, null, null, null, null, null, null, null, reports, null);
        var controller = new WebhookCTR(null, commands, mattermost);
        ReflectionTestUtils.setField(controller, "mattermostBotWebhookToken", "fake-inbound");
        var examples = Map.ofEntries(Map.entry("$개미", "개인 순매수 상위"), Map.entry("$외국인", "외국인 순매수 상위"),
                Map.entry("$기관", "기관 순매수 상위"), Map.entry("$연기금", "기금(한투) 순매수 상위"),
                Map.entry("$사모펀드", "사모펀드 순매수 상위"), Map.entry("$수급 삼성전자", "기관 세부"),
                Map.entry("$개미지표", "평균 등락"), Map.entry("$개미지표 120", "120일 중 1일"),
                Map.entry("$개미지표 강도", "순매수 비율"), Map.entry("$매집", "연속 순매수"),
                Map.entry("$손절", "하락 종목 중 개인 순매도 급증"), Map.entry("$이상수급", "평소보다 큰 순매수"));
        for (var example : examples.entrySet()) {
            server.expect(requestTo("https://mattermost.invalid/api/v4/posts")).andRespond(req -> {
                var post = MAPPER.readTree(((MockClientHttpRequest) req).getBodyAsBytes());
                assertThat(post.path("channel_id").asText()).isEqualTo(ChannelEnum.MATTERMOST_CHANNEL_BOT.getValue());
                assertThat(post.path("message").asText()).contains(example.getValue(), "\n\n| ", " |\n|", "코스피")
                        .doesNotContain("NaN", "Infinity", "조회할 수 없습니다");
                return withStatus(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON)
                        .body(MAPPER.writeValueAsString(((com.fasterxml.jackson.databind.node.ObjectNode) post)
                                .put("id", "confirmed"))).createResponse(req);
            });
        }
        for (String text : examples.keySet()) {
            var request = new WebhookDTO();
            request.setText(text);
            request.setPostId(UUID.randomUUID().toString());
            request.setToken("fake-inbound");
            request.setWebhookType("bob");
            request.setChannelId("untrusted");
            assertThat(controller.command(request).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(request.getDelivery()).isEqualTo(WebhookDTO.Delivery.CONFIRMED);
            assertThat(controller.command(request).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        server.verify();
    }

    @Test
    void allRankingsAndHistoryAreSignedAndDoNotDoubleCount() {
        for (int i = 0; i < 5; i++) add(i, stock("005930", "삼성전자", "1.015", 1981 * EOK),
                stock("000660", "SK하이닉스", "0.99", -9418 * EOK));
        assertThat(reports.render(COMMAND_210, "", "bot")).contains("삼성전자", "+1,981", "+1.50%").doesNotContain("SK하이닉스");
        assertThat(reports.render(COMMAND_211, "", "bot")).contains("SK하이닉스", "+9,418");
        assertThat(reports.render(COMMAND_212, "", "bot")).contains("+990.50");
        assertThat(reports.render(COMMAND_213, "", "bot")).contains("+495.25");
        assertThat(reports.render(COMMAND_214, "", "bot")).contains("+2,354.50");
        assertThat(reports.render(COMMAND_215, "삼성전자", "bot")).isEqualTo(reports.render(COMMAND_215, "005930", "bot"))
                .contains("5일 합계", "+9,905", "-9,905", "+4,952.50", "기관 세부");
        assertThat(reports.render(COMMAND_215, "sk 하이닉스", "bot")).contains("000660");
        assertThat(reports.render(COMMAND_215, "삼성화재", "bot")).contains("찾지 못");
    }

    @Test
    void streaksAndSignalsExcludeTodayFromBaselineAndDoNotInferRealizedLoss() {
        for (int i = 0; i <= 22; i++) add(i, stock("000001", "매도주", "0.97", i == 22 ? -100 * EOK : (i % 2 + 1) * EOK),
                stock("000002", "상승주", "1.02", i == 22 ? -100 * EOK : (i % 2 + 1) * EOK),
                stock("000003", "꾸준한주", "1.01", EOK));
        assertThat(reports.render(COMMAND_217, "", "bot")).contains("꾸준한주", "23+", "+23");
        assertThat(reports.render(COMMAND_218, "", "bot")).contains("매도주", "-203.00").doesNotContain("상승주", "꾸준한주", "손실");
        assertThat(reports.render(COMMAND_219, "", "bot")).contains("외국인", "+203.00").doesNotContain("꾸준한주");
    }

    @Test
    void strongBuyingSelectsAcrossTheUniverseAndCompoundsOverTradingDays() {
        for (int i = 0; i <= 20; i++) {
            var stocks = new ArrayList<>(IntStream.rangeClosed(1, 10).mapToObj(n ->
                    stock("10000" + (n % 10), "일반" + n, "1", EOK * 10)).toList());
            stocks.add(new FlowSnapshot.Stock("000001", "집중", new BigDecimal("1.10"), 2 * EOK, EOK, 0, 0, 0, 0));
            add(i, stocks.toArray(FlowSnapshot.Stock[]::new));
        }
        assertThat(reports.render(COMMAND_216, "120", "bot")).contains("요청 120일 중 1일", "+0.00%", "0/1");
        assertThat(reports.render(COMMAND_216, "강도", "bot")).contains("+1.00%", "+6.11%", "+57.27%", "1/1");
    }

    @Test
    void indexIsComparedOverSameDatesAndMissingMemberDoesNotInflateResults() {
        add(0, stock("000001", "A", "1", EOK), stock("000002", "B", "1", 2 * EOK));
        add(1, stock("000001", "A", "1.02", EOK));
        assertThat(reports.render(COMMAND_216, "", "bot")).contains("자료가 부족");
        var second = day(1, List.of(stock("000001", "A", "1.02", EOK), stock("000002", "B", "1", 0)));
        store.save(new FlowSnapshot(date(1), date(0), "KOSPI", "KRX", "kis", 2, true,
                2, BigDecimal.valueOf(1020), second.stocks()), "second");
        assertThat(new FlowReport(store, null, true, "bot").render(COMMAND_216, "1", "bot")).contains("+1.00%", "-1.00%p", "0/1", "집계 중");
    }

    @Test
    void honors120CompletedSelectionsDespiteWeekendsAndKeepsTheSameCohortAcrossHorizons() {
        for (int i = 0; i < 142; i++) {
            add(i, stock("005930", "테스트", "1.01", EOK));
        }
        assertThat(reports.render(COMMAND_216, "１２０", "bot"))
                .contains(date(2) + " ~ " + date(121), "120일 중 120일", "편입 120회", "고유 1종목",
                        "120/120", "+1.00%", "+5.10%", "+22.02%");
        assertThat(reports.render(COMMAND_216, "", "bot")).contains("60일 중 60일", "편입 60회");
        assertThat(reports.render(COMMAND_217, "", "bot")).contains("142+", "+142");
        assertThat(reports.render(COMMAND_219, "", "bot")).contains("변동 이력이 부족");
    }

    @Test
    void fills120SelectionsAcrossPagesWithoutIncludingStocksOutsideTheTopTen() {
        for (int i = 0; i < 145; i++) {
            boolean noBuys = i == 124 || i == 64;
            var stocks = IntStream.rangeClosed(1, 12).mapToObj(n ->
                    stock(Integer.toString(100000 + n), "종목" + n, n <= 2 ? "0.9" : "1.01",
                            noBuys ? 0 : n * EOK)).toArray(FlowSnapshot.Stock[]::new);
            add(i, stocks);
        }
        assertThat(reports.render(COMMAND_216, "120", "bot"))
                .contains(date(3) + " ~ " + date(123), "120일 중 120일", "미평가 2일",
                        "편입 1200회", "고유 10종목", "+1.00%", "+5.10%", "+22.02%", "120/120");
    }

    @Test
    void usesLastCompletedSelectionsEvenWhenSomeDaysHaveNoBuyersOrMissingPrices() {
        // Day 3 has no buyers. Day 2's only member disappears. Days 1 and 0 are complete.
        for (int i = 0; i < 24; i++) {
            if (i == 2) add(i, stock("000001", "A", "1.01", 0), stock("000002", "B", "1", EOK));
            else add(i, stock("000001", "A", "1.01", i == 3 ? 0 : EOK));
        }
        assertThat(reports.render(COMMAND_216, "2", "bot"))
                .contains("2일 중 2일", "편입 2회", "미평가 2일", "2/2", "+22.02%");
    }

    @Test
    void cachedResultsFollowRevisionsAndNewDaysOnOtherWorkers() {
        add(0, stock("000001", "A", "1", 10 * EOK));
        assertThat(reports.render(COMMAND_210, "", "bot")).contains("+10");
        store.save(new FlowSnapshot(date(0), date(-1), "KOSPI", "KRX", "kis", 2,
                true, 1, BigDecimal.valueOf(1000), List.of(stock("000001", "A", "1", 15 * EOK))), "changed");
        assertThat(reports.render(COMMAND_210, "", "bot")).contains("+15").doesNotContain("+10");
        add(1, stock("000001", "A", "1", 25 * EOK));
        assertThat(reports.render(COMMAND_210, "", "bot")).contains("+25");
    }

    @Test
    void snapshotRejectsDuplicatesAndUnitErrorsAndAConflictingRevisionCannotReplaceGoodData() {
        var stock = stock("000001", "종목", "1", EOK);
        assertThatThrownBy(() -> day(0, List.of(stock, stock)).validate(date(1))).hasMessageContaining("duplicate");
        assertThatThrownBy(() -> day(0, List.of(stock("000002", "단위", "1", 10001 * EOK))).validate(date(1)))
                .hasMessageContaining("unit");
        add(1, stock);
        add(0, stock);
        assertThatThrownBy(() -> store.save(day(1, List.of(stock)), "changed")).hasMessageContaining("Conflicting");
        assertThat(store.days()).extracting(FlowStore.Day::date).containsExactly(date(1), date(0));
        var duplicateRows = new FlowSnapshot(date(1), date(0), "KOSPI", "KRX", "kis", 2,
                true, 2, BigDecimal.valueOf(1000), List.of(stock, stock));
        assertThatThrownBy(() -> store.save(duplicateRows, "bad")).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(store.days().getFirst().revision()).isEqualTo(1);
        assertThat(store.entries(1, 1)).hasSize(1);
    }

    @Test
    void personalWebhookFollowsKisSettingsUnlessExplicitlyOverridden() {
        add(0, stock("005930", "삼성전자", "1", EOK));
        var context = new ApplicationContextRunner().withBean(FlowStore.class, () -> store)
                .withUserConfiguration(FlowReport.class, KisSettings.class);
        context.run(ctx -> assertThat(ctx.getBean(FlowReport.class).render(COMMAND_210, "", "bot"))
                .contains("활성화"));
        var configured = context.withPropertyValues("kis.appkey=fake", "kis.appsecret=secret");
        configured.run(ctx -> {
            for (String channel : List.of("bot", "bob"))
                assertThat(ctx.getBean(FlowReport.class).render(COMMAND_210, "", channel)).contains("삼성전자");
        });
        configured.withPropertyValues("stock.flow.publish=false").run(ctx ->
                assertThat(ctx.getBean(FlowReport.class).render(COMMAND_210, "", "bot")).contains("활성화"));
        context.withPropertyValues("stock.flow.publish=true", "stock.flow.channels=bob").run(ctx -> {
            assertThat(ctx.getBean(FlowReport.class).render(COMMAND_210, "", "bot")).contains("이 채널");
            assertThat(ctx.getBean(FlowReport.class).render(COMMAND_210, "", "bob")).contains("삼성전자");
        });
    }

    @Test
    void restrictsActualOutboundDestinationEvenWhenAnotherRouteCachedResults() {
        add(0, stock("005930", "삼성전자", "1", EOK));
        assertThat(reports.render(COMMAND_210, "", "bot")).contains("삼성전자");
        for (String route : new String[]{"bob", null, ""}) {
            assertThat(reports.render(COMMAND_210, "", route)).contains("이 채널").doesNotContain("삼성전자");
        }
    }

    @Test
    void disabledEmptyInvalidAndInsufficientAreDistinct() {
        assertThat(new FlowReport(null, null, false, "bot").render(COMMAND_210, "", "bot")).contains("활성화");
        assertThat(reports.render(COMMAND_210, "", "bot")).contains("확정된");
        for (String bad : List.of("0", "-1", "501", "120 강도", "abc", "1.5", "비교"))
            assertThat(reports.render(COMMAND_216, bad, "bot")).contains("사용법");
        assertThat(reports.render(COMMAND_215, "", "bot")).contains("사용법");
        for (WebhookEnum command : List.of(COMMAND_210, COMMAND_217, COMMAND_218, COMMAND_219))
            assertThat(reports.render(command, "extra", "bot")).contains("사용법");
        add(0, stock("000001", "삼성|@all", null, EOK), stock("000002", "삼성전자", "1", 0));
        assertThat(reports.render(COMMAND_215, "삼성", "bot")).contains("종목코드로").doesNotContain("@all");
        assertThat(reports.render(COMMAND_217, "", "bot")).contains("최소 5");
        assertThat(reports.render(COMMAND_218, "", "bot")).contains("최소 21");
    }
}
