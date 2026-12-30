package com.service.batch.hotdeal;

import com.service.batch.cron.writer.MattermostOutbox;
import com.service.batch.service.webhook.api.act.WebhookCTR;
import com.service.batch.service.webhook.api.biz.WebhookSVCImpl;
import com.service.batch.service.webhook.api.dto.WebhookDTO;
import com.service.batch.service.webhook.api.vo.MemberEnum;
import com.service.batch.service.webhook.api.vo.WebhookEnum;
import com.service.batch.utils.MattermostResetState;
import com.service.batch.utils.MattermostUtil;
import com.service.batch.utils.MattermostUtilImpl;
import com.service.batch.utils.enums.ChannelEnum;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

class HotdealCommandsTest {
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 29, 13, 50);
    private final HotdealStore store = mock(HotdealStore.class);
    private final HotdealSubscriptions rules = mock(HotdealSubscriptions.class);
    private final HotdealSettings settings = new HotdealSettings();
    private final MattermostUtil messages = mock(MattermostUtil.class);
    private final HotdealCommands hotdeals = new HotdealCommands(store, settings, rules,
            new StaticListableBeanFactory().getBeanProvider(MattermostOutbox.class), messages);
    private final WebhookSVCImpl webhook = new WebhookSVCImpl(messages, null, null, null, null, null, null, null, null, hotdeals);

    @BeforeEach
    void enable() {
        settings.setEnabled(true);
    }

    private String publicReply(String text) {
        var request = new WebhookDTO();
        request.setText(text);
        request.setWebhookType("bob");
        webhook.cmdCall(request);
        var reply = ArgumentCaptor.forClass(String.class);
        verify(messages).sendWebhookChannel(reply.capture(), same(request));
        verifyNoMoreInteractions(messages);
        clearInvocations(messages);
        return reply.getValue();
    }

    @Test
    void bothWebhookRoutesConfirmExactlyOneReplyAndKeepSubscriptionsPrivate() {
        var http = new RestTemplate();
        var server = MockRestServiceServer.bindTo(http).build();
        var sender = new MattermostUtilImpl(http, null, mock(MattermostResetState.class),
                "https://mattermost.invalid", "test-only");
        var handler = new HotdealCommands(store, settings, rules,
                new StaticListableBeanFactory().getBeanProvider(MattermostOutbox.class), sender);
        var actual = new WebhookSVCImpl(sender, null, null, null, null, null, null, null, null, handler);
        var controller = new WebhookCTR(null, actual, sender);
        ReflectionTestUtils.setField(controller, "mattermostBotWebhookToken", "test-inbound");
        when(rules.list(MemberEnum.YONG, "")).thenReturn("내 키워드 비공개");
        var mapper = new ObjectMapper();
        record Example(String text, boolean bot, String channel, String expected) {}
        var examples = List.of(
                new Example("$hs", true, ChannelEnum.MATTERMOST_CHANNEL_BOT.getValue(), "조건에 맞는 핫딜이 없습니다"),
                new Example("$핫딜상태", false, ChannelEnum.MATTERMOST_CHANNEL_BOB.getValue(), "핫딜 수집 상태"),
                new Example("$hl", false, MemberEnum.YONG.getDirectChannelId(), "내 키워드 비공개"));
        for (var example : examples) {
            server.expect(requestTo("https://mattermost.invalid/api/v4/posts")).andRespond(req -> {
                var body = (ObjectNode) mapper.readTree(((MockClientHttpRequest) req).getBodyAsBytes());
                assertThat(body.path("channel_id").asText()).isEqualTo(example.channel());
                assertThat(body.path("message").asText()).contains(example.expected());
                return withStatus(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON)
                        .body(mapper.writeValueAsString(body.put("id", "confirmed"))).createResponse(req);
            });
        }
        for (var example : examples) {
            var request = new WebhookDTO();
            request.setText(example.text());
            request.setPostId(java.util.UUID.randomUUID().toString());
            request.setChannelId("untrusted");
            request.setUserId(MemberEnum.YONG.getUserTokenId());
            request.setToken("test-inbound");
            for (int attempt = 0; attempt < 2; attempt++) {
                var response = example.bot() ? controller.command(request) : controller.webhook(request);
                assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            }
            assertThat(request.getDelivery()).isEqualTo(WebhookDTO.Delivery.CONFIRMED);
        }
        verify(rules).list(MemberEnum.YONG, "");
        server.verify();
    }

    @Test
    void latestResultsAreBoundedEscapedAndLinkToTheCollectedItem() {
        var deal = new Deal("SHEET", "k", "CLIEN", "제품 | @all", "https://hotdealsheet.com/deal/k",
                "USD", new BigDecimal("29.95"), BigDecimal.ZERO, "몰", "", NOW, false);
        when(store.search(eq(new HotdealQuery(List.of(), 0, 5)), any())).thenReturn(Collections.nCopies(6, deal));
        var reply = publicReply("$핫딜");
        assertThat(reply).contains("페이지 0", "다음 페이지 번호 1", "29.95 USD", "무료", "원장 API | 출처", "[핫딜시트](https://hotdealsheet.com/deal/k) | 클리앙", "13:50")
                .doesNotContain("@all").contains("제품 ｜ ＠all");
        assertThat(reply.lines().filter(line -> line.contains("https://hotdealsheet.com/deal/k"))).hasSize(5);
        verifyNoInteractions(rules);
    }

    @ParameterizedTest
    @ValueSource(strings = {"$hsa", "$HOTDEALSEARCHAPI", "$ㅗㄴㅁ"})
    void formerApiSearchUsesLocalPages(String alias) {
        assertThat(publicReply(alias + " 삼성 2")).contains("이 페이지");
        verify(store).search(eq(new HotdealQuery(List.of("삼성"), 2, 5)), any());
        verifyNoMoreInteractions(store);
    }

    @Test
    void acceptsProductModelsQuotesAndKoreanMobileInput() {
        assertThat(publicReply("$hs 아이폰 17")).contains("조건에 맞는 핫딜이 없습니다");
        verify(store).search(eq(new HotdealQuery(List.of("아이폰 17"), 0, 5)), any());
        publicReply("＄핫딜검색　\"아이폰 １７, 뽐뿌\"　１　１０");
        verify(store).search(eq(new HotdealQuery(List.of("뽐뿌", "아이폰 17"), 1, 10)), any());
        publicReply("$핫딜 0 10");
        verify(store).search(eq(new HotdealQuery(List.of(), 0, 10)), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"$핫딜 a,,b", "$hs a -1 3", "$핫딜 SSD 0 11", "$핫딜 0 0", "$hs ssd 10 10",
            "$hs \"오류", "$핫딜 ''. 0 2", "$hs a 123456789012345678901 3", "$핫딜상태 @all"})
    void rejectsBadInputsBeforeQuerying(String input) {
        assertThat(publicReply(input)).contains("사용법", "$도움말").doesNotContain("@all");
        verifyNoInteractions(store, rules);
    }

    @Test
    void statusDistinguishesPartialStaleAndThrottledSourcesWithoutAssumingDelivery() {
        when(store.feeds()).thenReturn(List.of(
                new HotdealStore.Feed("SHEET", "PARTIAL", NOW, NOW.minusMinutes(10), null, ""),
                new HotdealStore.Feed("STATUS", "STALE", NOW, NOW, null, "RULIWEB,CLIEN"),
                new HotdealStore.Feed("UJU", "THROTTLED", NOW, null, NOW.plusHours(1), ""),
                new HotdealStore.Feed("PPOMPPU", "DENIED", NOW, null, null, "")));
        when(store.gapCount()).thenReturn(2);
        when(store.origins(any())).thenReturn(List.of(new HotdealStore.Origin("SHEET","PPOMPPU", 4),
                new HotdealStore.Origin("UJU","UJU", 2), new HotdealStore.Origin("RULIWEB","RULIWEB", 1)));
        settings.setDmEnabled(true);
        assertThat(publicReply("$핫딜상태")).contains("부분 수집", "13:40", "루리웹, 클리앙", "호출 제한",
                "14:50 이후 재시도", "접근 제한", "미완료 페이지 구간 2개", "자동 DM은 꺼져", "핫딜시트 | 뽐뿌 | 4건", "우주딜 | 미확인 | 2건",
                "직접 수집 | 루리웹 | 1건");
    }

    @Test
    void statusIncludesTheChannelIntervalAndCapWhenTheOutboxIsReady() {
        settings.setChannelEnabled(true);
        var factory = new StaticListableBeanFactory();
        factory.addBean("outbox", mock(MattermostOutbox.class));
        var commands = new HotdealCommands(store, settings, rules, factory.getBeanProvider(MattermostOutbox.class), messages);
        var request = new WebhookDTO();
        request.setUserId(MemberEnum.YONG.getUserTokenId());
        commands.execute(WebhookEnum.COMMAND_605, "", request);
        verify(messages).sendWebhookChannel(contains("5분마다 중복 제외 전부 · 글당 최대 15건씩 분할"), same(request));
    }

    @Test
    void databaseFailureIsDistinctFromNoMatchesAndNeverEchoesTheQuery() {
        when(store.search(any(), any())).thenThrow(new DataAccessResourceFailureException("secret"));
        assertThat(publicReply("$핫딜 @all")).contains("결과를 확인하지 못했습니다").doesNotContain("@all", "secret", "없습니다");
    }

    @Test
    void disabledWorkerDoesNotNeedTheNewTables() {
        settings.setEnabled(false);
        assertThat(publicReply("$핫딜")).contains("꺼져");
        assertThat(publicReply("$핫딜상태")).contains("꺼져");
        verifyNoInteractions(store, rules);
    }

    @ParameterizedTest
    @ValueSource(strings = {"$hi 비밀", "$hl", "$hd 8"})
    void personalCommandsNeedAnExactKnownNonSystemUserId(String input) {
        for (String id : new String[]{null, "", MemberEnum.YONG.getUserId(), MemberEnum.SYSTEM.getUserTokenId()}) {
            var request = new WebhookDTO();
            request.setUserId(id);
            request.setUserName(MemberEnum.YONG.getUserId());
            request.setText(input);
            webhook.cmdCall(request);
            verify(messages).sendWebhookChannel(argThat(v -> v.contains("본인 계정") && !v.contains("비밀")), same(request));
        }
        verifyNoMoreInteractions(messages);
        verifyNoInteractions(store, rules);
    }
}
