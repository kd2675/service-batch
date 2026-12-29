package com.service.batch.utils;


import com.service.batch.database.batch.entity.ResetPointEntity;
import com.service.batch.database.batch.repository.ResetPointREP;
import com.service.batch.service.webhook.api.dto.WebhookDTO;
import com.service.batch.service.webhook.api.vo.MemberEnum;
import com.service.batch.utils.enums.ChannelEnum;
import com.service.batch.utils.vo.MattermostChannelVO;
import com.service.batch.utils.vo.MattermostPostVO;
import org.springframework.beans.factory.annotation.Value;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONException;
import org.json.JSONObject;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.client.RestClientException;

@Slf4j
@Service
public class MattermostUtilImpl implements MattermostUtil {
    private final String baseUrl;
    private final String botToken;

    private final RestTemplate restTemplate;
    private final ResetPointREP resetPointREP;
    private final MattermostResetState mattermostResetState;

    public MattermostUtilImpl(RestTemplate restTemplate, ResetPointREP resetPointREP, MattermostResetState mattermostResetState,
                              @Value("${mattermost.base-url}") String baseUrl,
                              @Value("${mattermost.system-bot-token}") String botToken) {
        this.restTemplate = restTemplate;
        this.resetPointREP = resetPointREP;
        this.mattermostResetState = mattermostResetState;
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.botToken = botToken;
    }

    private HttpHeaders headers() {
        if (botToken.isBlank() || baseUrl.isBlank()) {
            throw new IllegalStateException("Mattermost URL and system bot token must be configured");
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(botToken);
        return headers;
    }

    @Override
    public ResponseEntity<MattermostPostVO> send(String message, String channelId) {
        return post(message, channelId, true);
    }

    private ResponseEntity<MattermostPostVO> post(String message, String channelId, boolean trackReset) {
        if (mattermostResetState.isResetting(channelId)) {
            throw new MattermostResetBlockedException(channelId);
        }

        HttpHeaders headers = headers();

        // Request Body 설정
        JSONObject requestBody = new JSONObject();
        requestBody.put("message", message);
        requestBody.put("username", "system-bot");
        requestBody.put("channel_id", channelId);

        // Request Entity 생성
        HttpEntity<String> entity = new HttpEntity<>(requestBody.toString(), headers);

        // API 호출
        String url = baseUrl + "/api/v4/posts";

        try {
            ResponseEntity<MattermostPostVO> response = restTemplate.exchange(url, HttpMethod.POST, entity, MattermostPostVO.class);
            var post = response.getBody();
            if (response.getStatusCode().value() != 201 || post == null || post.getId() == null
                    || post.getId().isBlank() || !channelId.equals(post.getChannelId())
                    || !message.equals(post.getMessage()) || (post.getRootId() != null && !post.getRootId().isBlank())) {
                throw new MattermostUnconfirmedException();
            }
            return response;
        } catch (HttpClientErrorException | HttpServerErrorException e) {
            // A failed private command reply must not contribute to a reset of unrelated channels.
            if (!trackReset) {
                log.warn("Mattermost direct command reply failed status={}", e.getStatusCode().value());
                throw e;
            }
            log.error("mattermost send error -> {}", e.toString());

            ResetPointEntity resetPointEntity = ResetPointEntity.builder()
                    .pointId(2)
                    .pointExplain("mattermost send error")
                    .build();
            resetPointREP.save(resetPointEntity);

            throw e;
        }
    }

    @Override
    public ResponseEntity<MattermostPostVO> sendWebhookChannel(String message, WebhookDTO webhookVO) {
        String channel = ChannelEnum.webhookChannel(webhookVO.getWebhookType()).getValue();
        return reply(message, webhookVO, channel, true);
    }

    @Override
    public ResponseEntity<MattermostPostVO> sendWebhookDirect(String message, WebhookDTO webhookVO) {
        String channel = MemberEnum.requester(webhookVO.getUserId()).map(MemberEnum::getDirectChannelId)
                .orElseThrow(() -> new IllegalArgumentException("No direct channel for this requester"));
        return reply(message, webhookVO, channel, false);
    }

    private ResponseEntity<MattermostPostVO> reply(String message, WebhookDTO webhookVO, String channel, boolean trackReset) {
        if (webhookVO.getDelivery() != WebhookDTO.Delivery.NOT_SENT) throw new MattermostUnconfirmedException();
        try {
            var response = post(message, channel, trackReset);
            webhookVO.confirmDelivery();
            return response;
        } catch (HttpClientErrorException rejected) {
            throw rejected;
        } catch (RestClientException | MattermostUnconfirmedException unknown) {
            webhookVO.markUnconfirmed();
            throw new MattermostUnconfirmedException();
        }
    }

    @Override
    public ResponseEntity<MattermostPostVO> sendBotChannel(String message) {
        String channelId = ChannelEnum.MATTERMOST_CHANNEL_BOT.getValue();
        return send(message, channelId);
    }

    @Override
    public ResponseEntity<MattermostPostVO> sendCoinChannel(String message) {
        String channelId = ChannelEnum.MATTERMOST_CHANNEL_COIN.getValue();
        return send(message, channelId);
    }

    @Override
    public ResponseEntity<MattermostPostVO> sendNewsChannel(String message) {
        String channelId = ChannelEnum.MATTERMOST_CHANNEL_NEWS.getValue();
        return send(message, channelId);
    }

    @Override
    public ResponseEntity<MattermostPostVO> sendNewsFlashChannel(String message) {
        String channelId = ChannelEnum.MATTERMOST_CHANNEL_NEWS_FLASH.getValue();
        return send(message, channelId);
    }

    @Override
    public ResponseEntity<MattermostPostVO> sendNewsMarketingChannel(String message) {
        String channelId = ChannelEnum.MATTERMOST_CHANNEL_NEWS_MARKETING.getValue();
        return send(message, channelId);
    }

    @Override
    public ResponseEntity<MattermostPostVO> sendNewsStockChannel(String message) {
        String channelId = ChannelEnum.MATTERMOST_CHANNEL_NEWS_STOCK.getValue();
        return send(message, channelId);
    }

    @Override
    public ResponseEntity<MattermostPostVO> sendHotdealChannel(String message) {
        String channelId = ChannelEnum.MATTERMOST_CHANNEL_HOTDEAL.getValue();
        return send(message, channelId);
    }

    @Override
    public ResponseEntity<MattermostChannelVO> selectAllChannel(String channelId) {
        HttpHeaders headers = headers();

        // Request Body 설정
        JSONObject requestBody = new JSONObject();

        // Request Entity 생성
        HttpEntity<String> entity = new HttpEntity<>(requestBody.toString(), headers);

        // API 호출
        String url = baseUrl + "/api/v4/channels/" + channelId + "/posts?page=0&per_page=100";

        try {
            ResponseEntity<MattermostChannelVO> response = restTemplate.exchange(url, HttpMethod.GET, entity, MattermostChannelVO.class);
            return response;
        } catch (HttpClientErrorException | HttpServerErrorException e) {
            log.error("mattermost selectAllChannel error -> {}", e.toString());
            throw e;
        }
    }

    @Override
    public ResponseEntity delete(String sentId) {
        return delete(sentId, true);
    }

    @Override
    public ResponseEntity deleteForReset(String sentId) {
        return delete(sentId, false);
    }

    private ResponseEntity delete(String sentId, boolean saveResetPoint) {
        HttpHeaders headers = headers();

        // Request Body 설정
        JSONObject requestBody = new JSONObject();

        // Request Entity 생성
        HttpEntity<String> entity = new HttpEntity<>(requestBody.toString(), headers);

        // API 호출
        String url = baseUrl + "/api/v4/posts/" + sentId;

        try {
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.DELETE, entity, String.class);
            return response;
        } catch (HttpClientErrorException | HttpServerErrorException e) {
            if (e.getStatusCode().value() == 404 && isMissingPost(e.getResponseBodyAsString())) {
                return ResponseEntity.noContent().build();
            }
            log.error("mattermost delete error -> {}", e.toString());

            if (saveResetPoint) {
                ResetPointEntity resetPointEntity = ResetPointEntity.builder()
                        .pointId(1)
                        .pointExplain("mattermost delete error")
                        .build();
                resetPointREP.save(resetPointEntity);
            }

            throw e;
        }
    }

    private boolean isMissingPost(String body) {
        try {
            return "app.post.get.app_error".equals(new JSONObject(body).optString("id"));
        } catch (JSONException e) {
            return false;
        }
    }

}
