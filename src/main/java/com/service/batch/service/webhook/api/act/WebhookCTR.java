package com.service.batch.service.webhook.api.act;


import com.service.batch.service.ReportCache;
import com.service.batch.utils.enums.ChannelEnum;
import com.service.batch.service.webhook.api.biz.WebhookCMD;
import com.service.batch.utils.MattermostUnconfirmedException;
import com.service.batch.service.webhook.api.dto.WebhookDTO;
import com.service.batch.utils.MattermostUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.HashMap;
import java.util.Objects;

@Slf4j
@RequiredArgsConstructor
@RestController
@RequestMapping("/service/batch/webhook")
public class WebhookCTR {
    @Nullable
    private final SharedWebhookDelivery shared;
    private final WebhookCMD webhookCMD;
    private final ReportCache<Boolean> delivered = new ReportCache<>(2048, Duration.ofMinutes(10));
    private final MattermostUtil mattermostUtil;

    @Value("${webhook.mattermost.bot-token:}")
    private String mattermostBotWebhookToken;

    @Value("${webhook.mattermost.bob-token:}")
    private String mattermostBobWebhookToken;

    @PostMapping("test")
    public ResponseEntity<String> test(@RequestBody final WebhookDTO webhookDTO){
        if (!isValidMattermostToken(webhookDTO)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }

        String text = webhookDTO.getText().replace(webhookDTO.getTriggerWord() + " ", "");

        mattermostUtil.sendBotChannel(text);

        return ResponseEntity.ok("OK");
    }

    @PostMapping("/")
    public ResponseEntity<HashMap<String, String>> webhook(@RequestBody final WebhookDTO webhookDTO){
        if (!isValidMattermostToken(webhookDTO)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }

        return dispatch(webhookDTO, ChannelEnum.MATTERMOST_CHANNEL_BOB);
    }

    @PostMapping("/cmd")
    public ResponseEntity<HashMap<String, String>> command(@RequestBody final WebhookDTO webhookDTO){
        if (!isValidMattermostToken(webhookDTO)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }

        return dispatch(webhookDTO, ChannelEnum.MATTERMOST_CHANNEL_BOT);
    }

    private ResponseEntity<HashMap<String, String>> dispatch(WebhookDTO request, ChannelEnum destination) {
        request.setWebhookType(destination.getKey());
        String id = request.getPostId();
        boolean confirmed;
        if (id == null || id.isBlank()) {
            confirmed = execute(request);
        } else {
            if (!id.matches("[a-zA-Z0-9_-]{1,64}")) return ResponseEntity.badRequest().build();
            String key = destination.deliveryPrefix() + ":" + id;
            confirmed = shared == null ? delivered.get(key, () -> execute(request))
                    : shared.dispatch(key, () -> execute(request));
        }
        if (!confirmed) {
            log.warn("Mattermost delivery pending or unconfirmed, postId={}", id);
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
        }
        return ResponseEntity.ok(new HashMap<>());
    }

    private boolean execute(WebhookDTO request) {
        try {
            webhookCMD.cmdCall(request);
        } catch (MattermostUnconfirmedException unknown) {
            return false;
        } catch (RuntimeException failure) {
            if (request.getDelivery() == WebhookDTO.Delivery.NOT_SENT) throw failure;
            log.warn("Webhook processing failed after send, postId={}", request.getPostId(), failure);
        }
        return request.getDelivery() == WebhookDTO.Delivery.CONFIRMED;
    }

    private boolean isValidMattermostToken(WebhookDTO webhookDTO) {
        if (webhookDTO.getToken() == null) {
            return false;
        }

        return isSameToken(mattermostBotWebhookToken, webhookDTO.getToken())
                || isSameToken(mattermostBobWebhookToken, webhookDTO.getToken());
    }

    private boolean isSameToken(String configuredToken, String requestToken) {
        return configuredToken != null
                && !configuredToken.isBlank()
                && Objects.equals(configuredToken, requestToken);
    }
}
