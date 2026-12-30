package com.service.batch.utils;

import com.service.batch.service.webhook.api.dto.WebhookDTO;
import com.service.batch.service.webhook.api.vo.MemberEnum;
import com.service.batch.utils.enums.ChannelEnum;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestTemplate;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

class MattermostDeliveryTest {
    private final RestTemplate http = new RestTemplate();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(http).build();

    @Test
    void postsNewMessagesToConfiguredChannelsOnly() {
        var sender = new MattermostUtilImpl(http, "http://mattermost.test/", "test-only");
        for (var channel : new ChannelEnum[]{ChannelEnum.MATTERMOST_CHANNEL_BOB, ChannelEnum.MATTERMOST_CHANNEL_BOT}) {
            server.expect(requestTo("http://mattermost.test/api/v4/posts")).andExpect(method(HttpMethod.POST))
                    .andExpect(header("Authorization", "Bearer test-only"))
                    .andExpect(jsonPath("$.channel_id").value(channel.getValue()))
                    .andExpect(jsonPath("$.root_id").doesNotExist())
                    .andRespond(withStatus(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON).body("{\"id\":\"reply\",\"channel_id\":\"" + channel.getValue() + "\",\"message\":\"테스트\"}"));
        }
        for (String type : new String[]{"bob", "bot"}) {
            var request = new WebhookDTO();
            request.setChannelId("unrelated");
            request.setPostId("parent");
            request.setWebhookType(type);
            assertThat(sender.sendWebhookChannel("테스트", request).getBody().getId()).isEqualTo("reply");
        }
        server.verify();
    }

    @Test
    void personalRepliesUseOnlyTheDirectChannelForTheWebhookUserAndConfirmOnce() throws Exception {
        var sender = new MattermostUtilImpl(http, "http://mattermost.test", "test-only");
        var member = MemberEnum.YONG;
        var request = new com.fasterxml.jackson.databind.ObjectMapper().readValue("""
                {"user_id":"%s","user_name":"another","channel_id":"untrusted","webhookType":"bob"}
                """.formatted(member.getUserTokenId()), WebhookDTO.class);
        server.expect(requestTo("http://mattermost.test/api/v4/posts"))
                .andExpect(jsonPath("$.channel_id").value(member.getDirectChannelId()))
                .andRespond(withStatus(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"id\":\"dm\",\"channel_id\":\"" + member.getDirectChannelId() + "\",\"message\":\"개인 응답\"}"));
        sender.sendWebhookDirect("개인 응답", request);
        assertThat(request.getDelivery()).isEqualTo(WebhookDTO.Delivery.CONFIRMED);
        assertThatThrownBy(() -> sender.sendWebhookDirect("개인 응답", request)).isInstanceOf(MattermostUnconfirmedException.class);
        for (String id : new String[]{null, "unknown", member.getUserId(), MemberEnum.SYSTEM.getUserTokenId()}) {
            var unknown = new WebhookDTO();
            unknown.setUserId(id);
            assertThatThrownBy(() -> sender.sendWebhookDirect("개인 응답", unknown)).isInstanceOf(IllegalArgumentException.class);
        }
        server.verify();
    }

    @Test
    void unconfirmedDmDoesNotFallBackToTheSharedChannel() {
        var sender = new MattermostUtilImpl(http, "http://mattermost.test", "test-only");
        var request = new WebhookDTO();
        request.setUserId(MemberEnum.YONG.getUserTokenId());
        request.setWebhookType("bot");
        server.expect(requestTo("http://mattermost.test/api/v4/posts"))
                .andRespond(withStatus(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON).body("{}"));
        assertThatThrownBy(() -> sender.sendWebhookDirect("개인 응답", request)).isInstanceOf(MattermostUnconfirmedException.class);
        assertThat(request.getDelivery()).isEqualTo(WebhookDTO.Delivery.UNCONFIRMED);
        assertThatThrownBy(() -> sender.sendWebhookChannel("개인 응답", request)).isInstanceOf(MattermostUnconfirmedException.class);
        server.verify();
    }

    @Test
    void rejectedPrivateCommandsDoNotFallBackToSharedChannels() {
        var sender = new MattermostUtilImpl(http, "http://mattermost.test", "test-only");
        var request = new WebhookDTO();
        request.setUserId(MemberEnum.WOO.getUserTokenId());
        server.expect(requestTo("http://mattermost.test/api/v4/posts")).andRespond(withStatus(HttpStatus.FORBIDDEN));
        assertThatThrownBy(() -> sender.sendWebhookDirect("개인 응답", request))
                .isInstanceOf(org.springframework.web.client.HttpClientErrorException.class);
        server.verify();
    }

    @Test
    void repeatedFailuresCannotBlockTheNextChannelDelivery() {
        var sender = new MattermostUtilImpl(http, "http://mattermost.test", "test-only");
        var target = ChannelEnum.MATTERMOST_CHANNEL_NEWS_FLASH.getValue();
        for (int i = 0; i < 3; i++) {
            server.expect(requestTo("http://mattermost.test/api/v4/posts")).andExpect(method(HttpMethod.POST))
                    .andRespond(withStatus(HttpStatus.BAD_GATEWAY));
        }
        server.expect(requestTo("http://mattermost.test/api/v4/posts")).andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.channel_id").value(target))
                .andRespond(withStatus(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"id\":\"sent\",\"channel_id\":\"" + target + "\",\"message\":\"ok\"}"));

        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> sender.sendCoinChannel("failed")).isInstanceOf(HttpServerErrorException.class);
        }
        assertThat(sender.sendNewsFlashChannel("ok").getBody().getId()).isEqualTo("sent");
        server.verify();
    }

    @Test
    void missingTokenStopsBeforeSending() {
        var sender = new MattermostUtilImpl(http, "http://mattermost.test", "");
        assertThatThrownBy(() -> sender.sendBotChannel("test")).isInstanceOf(IllegalStateException.class);
        server.verify();
    }

    @Test
    void rejectsMissingIdMismatchedChannelOrUnexpectedMessage() {
        var sender = new MattermostUtilImpl(http, "http://mattermost.test", "test-only");
        for (String response : new String[]{"{}", "{\"id\":\"id\",\"channel_id\":\"elsewhere\",\"message\":\"ok\"}",
                "{\"id\":\"id\",\"channel_id\":\"expected\",\"message\":\"other\"}"}) {
            server.expect(requestTo("http://mattermost.test/api/v4/posts")).andRespond(
                    withStatus(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON).body(response));
        }
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> sender.send("ok", "expected")).isInstanceOf(MattermostUnconfirmedException.class);
        }
        server.verify();
    }

    @Test
    void mapsMattermostFieldsWithoutShifting() throws Exception {
        var post = new com.fasterxml.jackson.databind.ObjectMapper().readValue("""
                {"id":"p","channel_id":"chan","user_id":"u","is_pinned":true,"edit_at":123,"delete_at":456,
                 "participants":["one","two"],"new_field":0}
                """, com.service.batch.utils.vo.MattermostPostVO.class);
        assertThat(post.getChannelId()).isEqualTo("chan");
        assertThat(post.getUserId()).isEqualTo("u");
        assertThat(post.getIsPinned()).isEqualTo("true");
        assertThat(post.getEditAt()).isEqualTo("123");
        assertThat(post.getDeleteAt()).isEqualTo("456");
    }

    @Test
    void guardsProductionAndDurableDispatchBeforeWorkersCanClaimMessages() {
        var env = new org.springframework.mock.env.MockEnvironment();
        assertThatThrownBy(() -> new MattermostConfigurationHealth(env, "http://test", "", true))
                .isInstanceOf(IllegalStateException.class);
        env.setActiveProfiles("prod-backup");
        assertThatThrownBy(() -> new MattermostConfigurationHealth(env, "http://test", " ", false))
                .isInstanceOf(IllegalStateException.class);
        assertThat(new MattermostConfigurationHealth(env, "http://test", "token", false).health().getStatus())
                .isEqualTo(org.springframework.boot.actuate.health.Status.UP);
    }

    @Test
    void webhookKeysKeepExistingDestinationsAndDeliveryPrefixes() {
        for (var destination : new ChannelEnum[]{ChannelEnum.MATTERMOST_CHANNEL_BOB, ChannelEnum.MATTERMOST_CHANNEL_BOT}) {
            assertThat(ChannelEnum.webhookChannel(destination.getKey())).isSameAs(destination);
            assertThat(ChannelEnum.webhookChannel(destination.deliveryPrefix())).isSameAs(destination);
        }
        assertThat(ChannelEnum.webhookChannel("a").getKey()).isEqualTo("bob");
        assertThat(ChannelEnum.webhookChannel("b").getKey()).isEqualTo("bot");
        assertThatThrownBy(() -> ChannelEnum.webhookChannel("news")).isInstanceOf(IllegalArgumentException.class);
    }
}
