package com.service.batch.utils;


import com.fasterxml.jackson.databind.JsonNode;
import com.service.batch.database.batch.entity.ResetPointEntity;
import com.service.batch.hotdeal.HotdealDigest;
import com.service.batch.hotdeal.HotdealDm;
import com.service.batch.database.batch.repository.ResetPointREP;
import com.service.batch.service.webhook.api.dto.WebhookDTO;
import com.service.batch.service.webhook.api.vo.MemberEnum;
import com.service.batch.utils.enums.ChannelEnum;
import com.service.batch.utils.vo.MattermostChannelVO;
import com.service.batch.utils.vo.MattermostPostVO;
import org.springframework.beans.factory.annotation.Autowired;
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

import java.time.Duration;

@Slf4j
@Service
public class MattermostUtilImpl implements MattermostUtil {
    private final String baseUrl;
    private final String botToken;

    private final RestTemplate restTemplate;
    private final RestTemplate digestHttp;
    private final ResetPointREP resetPointREP;
    private final MattermostResetState mattermostResetState;

    @Autowired
    MattermostUtilImpl(RestTemplate restTemplate, ResetPointREP resetPointREP, MattermostResetState mattermostResetState,
                       @Value("${mattermost.base-url}") String baseUrl,
                       @Value("${mattermost.system-bot-token}") String botToken, HotdealTransport transport) {
        this(restTemplate, resetPointREP, mattermostResetState, baseUrl, botToken, transport.http);
    }

    public MattermostUtilImpl(RestTemplate restTemplate, ResetPointREP resetPointREP, MattermostResetState mattermostResetState,
                              String baseUrl, String botToken) {
        this(restTemplate, resetPointREP, mattermostResetState, baseUrl, botToken, restTemplate);
    }

    private MattermostUtilImpl(RestTemplate restTemplate, ResetPointREP resetPointREP, MattermostResetState mattermostResetState,
                               String baseUrl, String botToken, RestTemplate digestHttp) {
        this.restTemplate = restTemplate;
        this.digestHttp = digestHttp;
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
        return post(message, channelId, trackReset, HotdealDigest.CHANNEL.equals(channelId) ? digestHttp : restTemplate);
    }

    private ResponseEntity<MattermostPostVO> post(String message, String channelId, boolean trackReset, RestTemplate http) {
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
            ResponseEntity<MattermostPostVO> response = http.exchange(url, HttpMethod.POST, entity, MattermostPostVO.class);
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
                log.warn("Mattermost isolated delivery failed status={}", e.getStatusCode().value());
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
        verifySystemBot();
        return verifiedHotdeal(message, HotdealDigest.CHANNEL);
    }

    @Override
    public ResponseEntity<MattermostPostVO> sendHotdealDirect(String message, String channelId) {
        var recipient = HotdealDm.recipient(channelId).orElseThrow(MattermostUnconfirmedException::new);
        verifySystemBot();
        JsonNode channel = getJson("/channels/" + channelId);
        String bot = MemberEnum.SYSTEM.getUserTokenId();
        String user = recipient.getUserTokenId();
        String name = channel.path("name").asText();
        if (!channelId.equals(channel.path("id").textValue()) || !"D".equals(channel.path("type").textValue())
                || channel.path("delete_at").asLong(-1) != 0
                || !(name.equals(bot + "__" + user) || name.equals(user + "__" + bot))) {
            throw new MattermostUnconfirmedException();
        }
        return verifiedHotdeal(message, channelId);
    }

    private ResponseEntity<MattermostPostVO> verifiedHotdeal(String message, String channelId) {
        var response = post(message, channelId, false, digestHttp);
        var created = response.getBody();
        if (created == null || !created.getId().matches("[a-z0-9]{26}")
                || !MemberEnum.SYSTEM.getUserTokenId().equals(created.getUserId())) {
            throw new MattermostUnconfirmedException();
        }
        JsonNode stored = getJson("/posts/" + created.getId());
        if (!sameHotdeal(stored, created.getId(), message, channelId)) throw new MattermostUnconfirmedException();
        return response;
    }

    private JsonNode getJson(String path) {
        var result = digestHttp.exchange(baseUrl + "/api/v4" + path, HttpMethod.GET,
                new HttpEntity<>(headers()), JsonNode.class);
        if (result.getStatusCode() != HttpStatus.OK || result.getBody() == null) {
            throw new MattermostUnconfirmedException();
        }
        return result.getBody();
    }

    private void verifySystemBot() {
        JsonNode me = getJson("/users/me");
        if (!MemberEnum.SYSTEM.getUserTokenId().equals(me.path("id").textValue())
                || !me.path("is_bot").asBoolean(false) || me.path("delete_at").asLong(-1) != 0) {
            throw new IllegalStateException("Unexpected Mattermost system bot");
        }
    }

    private static boolean sameHotdeal(JsonNode post, String id, String message, String channelId) {
        return id.equals(post.path("id").textValue())
                && MemberEnum.SYSTEM.getUserTokenId().equals(post.path("user_id").textValue())
                && channelId.equals(post.path("channel_id").textValue())
                && message.equals(post.path("message").textValue())
                && "".equals(post.path("root_id").textValue()) && "".equals(post.path("type").textValue())
                && post.path("delete_at").asLong(-1) == 0;
    }

    @Override
    public Removal removeHotdealDigest(String postId, String message, long queuedAt, long cutoff) {
        if (postId == null || !postId.matches("[a-z0-9]{26}") || message == null || message.isBlank()) {
            return Removal.PROTECTED;
        }
        if (queuedAt > cutoff) return Removal.TOO_RECENT;
        verifySystemBot();
        String path = "/posts/" + postId;
        try {
            // Fetch root and replies together immediately before removal. Fail closed on missing fields.
            JsonNode thread = getJson(path + "/thread?perPage=2");
            JsonNode post = thread.path("posts").path(postId);
            if (!sameHotdeal(post, postId, message, HotdealDigest.CHANNEL)
                    || !thread.path("posts").isObject() || thread.path("posts").size() != 1
                    || !thread.path("order").isArray() || thread.path("order").size() != 1
                    || !postId.equals(thread.path("order").path(0).textValue())
                    || !thread.path("has_next").isBoolean() || thread.path("has_next").booleanValue()
                    || thread.path("first_inaccessible_post_time").asLong(0) != 0
                    || !post.path("is_pinned").isBoolean() || post.path("is_pinned").booleanValue()
                    || post.path("edit_at").asLong(-1) != 0 || post.path("reply_count").asLong(-1) != 0
                    || post.path("last_reply_at").asLong(-1) != 0 || post.path("file_ids").size() != 0
                    || post.path("has_reactions").asBoolean(false) || post.path("metadata").path("reactions").size() != 0) {
                return Removal.PROTECTED;
            }
            long created = post.path("create_at").asLong(-1);
            if (created < queuedAt - Duration.ofMinutes(1).toMillis()
                    || created > queuedAt + Duration.ofMinutes(18).toMillis()) return Removal.PROTECTED;
            if (created > cutoff) return Removal.TOO_RECENT;
            var result = digestHttp.exchange(baseUrl + "/api/v4" + path, HttpMethod.DELETE,
                    new HttpEntity<>(headers()), JsonNode.class);
            if (result.getStatusCode() != HttpStatus.OK || result.getBody() == null
                    || !"OK".equals(result.getBody().path("status").textValue())) {
                throw new IllegalStateException("Unconfirmed Mattermost digest removal");
            }
            return Removal.REMOVED;
        } catch (HttpClientErrorException.NotFound missing) {
            if (isMissingPost(missing.getResponseBodyAsString())) return Removal.MISSING;
            throw missing;
        }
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
