package com.service.batch.service.webhook.api.act;

import com.service.batch.service.webhook.api.biz.WebhookCMD;
import com.service.batch.service.webhook.api.dto.WebhookDTO;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class WebhookDeliveryTest {
    private final WebhookCMD commands = mock(WebhookCMD.class);
    private final WebhookCTR controller = new WebhookCTR(null, commands, null);

    private WebhookDTO request(String id) {
        ReflectionTestUtils.setField(controller, "mattermostBotWebhookToken", "test-only");
        var request = new WebhookDTO();
        request.setText("$주사위");
        request.setPostId(id);
        request.setToken("test-only");
        return request;
    }

    @Test
    void rejectsInvalidTokenThenDeduplicatesPerDestinationNotPerCommand() {
        var invalid = request("1");
        invalid.setToken("other");
        assertThat(controller.command(invalid).getStatusCode().value()).isEqualTo(401);
        verifyNoInteractions(commands);
        doAnswer(call -> { call.getArgument(0, WebhookDTO.class).confirmDelivery(); return null; })
                .when(commands).cmdCall(any());
        assertThat(controller.command(request("1")).getStatusCode().value()).isEqualTo(200);
        assertThat(controller.command(request("1")).getStatusCode().value()).isEqualTo(200);
        controller.webhook(request("1"));
        controller.command(request("2"));
        verify(commands, times(3)).cmdCall(any());
    }

    @Test
    void failuresMayRetryAndMissingIdsNeverCollide() {
        doThrow(new IllegalStateException()).doNothing().when(commands).cmdCall(any());
        assertThatThrownBy(() -> controller.command(request("1"))).isInstanceOf(IllegalStateException.class);
        controller.command(request("1"));
        controller.command(request(null));
        controller.command(request(null));
        verify(commands, times(4)).cmdCall(any());
    }

    @Test
    void neverAcknowledgesAnUnconfirmedPostAndDoesNotRepeatItBlindly() {
        doThrow(new com.service.batch.utils.MattermostUnconfirmedException()).when(commands).cmdCall(any());
        assertThat(controller.command(request("pending")).getStatusCode().value()).isEqualTo(502);
        assertThat(controller.command(request("pending")).getStatusCode().value()).isEqualTo(502);
        verify(commands).cmdCall(any());
    }

    @Test
    void aSilentHandlerIsNotASuccess() {
        assertThat(controller.webhook(request("silent")).getStatusCode().value()).isEqualTo(502);
    }

    @Test
    void twoInstancesShareOutcomesAndOnlyRetryKnownFailures() {
        var db = new org.h2.jdbcx.JdbcDataSource();
        db.setURL("jdbc:h2:mem:webhook-" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("db/ddl/webhook_delivery.sql")).execute(db);
        var a = new SharedWebhookDelivery(db);
        var b = new SharedWebhookDelivery(db);
        assertThat(a.dispatch("a:1", () -> {
            assertThat(b.dispatch("a:1", () -> { throw new AssertionError(); })).isFalse();
            return true;
        })).isTrue();
        assertThat(b.dispatch("a:1", () -> { throw new AssertionError(); })).isTrue();
        assertThat(a.dispatch("b:1", () -> false)).isFalse();
        assertThat(b.dispatch("b:1", () -> { throw new AssertionError(); })).isFalse();
        assertThatThrownBy(() -> a.dispatch("a:2", () -> { throw new IllegalArgumentException(); }))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(b.dispatch("a:2", () -> true)).isTrue();
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(db);
        jdbc.update("UPDATE WEBHOOK_DELIVERY SET expires_at=TIMESTAMPADD(MINUTE,-1,CURRENT_TIMESTAMP)");
        a.expire();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM WEBHOOK_DELIVERY", Integer.class)).isZero();
    }

    @Test
    void routesByEndpointRegardlessOfIncomingChannelKey() {
        var bob = request("same");
        var bot = request("same");
        bob.setWebhookType("bot");
        bot.setWebhookType("bob");
        controller.webhook(bob);
        controller.command(bot);
        assertThat(bob.getWebhookType()).isEqualTo("bob");
        assertThat(bot.getWebhookType()).isEqualTo("bot");
        verify(commands, times(2)).cmdCall(any());
    }
}
