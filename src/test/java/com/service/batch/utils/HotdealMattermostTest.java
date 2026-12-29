package com.service.batch.utils;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.service.batch.database.batch.repository.ResetPointREP;
import com.service.batch.hotdeal.HotdealDigest;
import com.service.batch.service.webhook.api.vo.MemberEnum;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import static com.service.batch.utils.MattermostUtil.Removal.*;
import static org.assertj.core.api.Assertions.*;
import static org.hamcrest.Matchers.endsWith;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class HotdealMattermostTest {
    private static final String ID = "a".repeat(26);
    private static final String BOT = MemberEnum.SYSTEM.getUserTokenId();
    private static final String POST = "/api/v4/posts/" + ID;
    private static final long QUEUED = 1_800_000_000_000L;
    private static final ObjectMapper JSON = new ObjectMapper();
    private final RestTemplate http = new RestTemplate();
    private final ResetPointREP reset = mock(ResetPointREP.class);
    private final MattermostUtilImpl api = new MattermostUtilImpl(http, reset, mock(MattermostResetState.class),
            "http://mattermost.test/", "test");
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(http).build();

    private void bot() {
        server.expect(requestTo(endsWith("/users/me"))).andExpect(method(HttpMethod.GET))
                .andExpect(header("Authorization", "Bearer test"))
                .andRespond(withSuccess(JSON.createObjectNode().put("id", BOT).put("is_bot",true)
                        .put("delete_at", 0).toString(), MediaType.APPLICATION_JSON));
    }

    private ObjectNode post() {
        return JSON.createObjectNode().put("id", ID).put("channel_id", HotdealDigest.CHANNEL)
                .put("user_id", BOT).put("type","").put("root_id","").put("message","digest")
                .put("is_pinned",false).put("edit_at",0).put("delete_at",0).put("reply_count",0)
                .put("last_reply_at",0).put("create_at",QUEUED+5000);
    }

    private void thread(ObjectNode root, String fault) {
        ObjectNode response = JSON.createObjectNode().put("has_next", fault.equals("more"));
        response.putArray("order").add(ID);
        var posts = response.putObject("posts");
        posts.set(ID,root);
        if (fault.equals("reply")) posts.putObject("reply").put("root_id",ID);
        server.expect(requestTo(endsWith(POST + "/thread?perPage=2"))).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(response.toString(),MediaType.APPLICATION_JSON));
    }

    @Test
    void checksAccountBeforePostingAndReadsBackExactBodyAndChannel() {
        bot();
        server.expect(requestTo(endsWith("/api/v4/posts"))).andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.channel_id").value(HotdealDigest.CHANNEL))
                .andRespond(withStatus(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON).body(post().toString()));
        server.expect(requestTo(endsWith(POST))).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(post().toString(),MediaType.APPLICATION_JSON));
        assertThat(api.sendHotdealChannel("digest").getBody().getId()).isEqualTo(ID);
        verifyNoInteractions(reset);
        server.verify();
    }

    @Test
    void privateHotdealMustMatchTheRegisteredRecipientAndReadBackTheExactPost() {
        var member = MemberEnum.values()[0];
        String dm = member.getDirectChannelId();
        var body = post().put("channel_id", dm);
        bot();
        server.expect(requestTo(endsWith("/channels/" + dm))).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(JSON.createObjectNode().put("id", dm).put("type", "D")
                        .put("delete_at", 0).put("name", member.getUserTokenId() + "__" + BOT).toString(),
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(endsWith("/api/v4/posts"))).andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.channel_id").value(dm))
                .andRespond(withStatus(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON).body(body.toString()));
        server.expect(requestTo(endsWith(POST))).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(body.toString(), MediaType.APPLICATION_JSON));
        assertThat(api.sendHotdealDirect("digest", dm).getBody().getId()).isEqualTo(ID);
        server.verify();
        verifyNoInteractions(reset);
    }

    @Test
    void refusesGroupAndMisdirectedPrivateNotificationsBeforeSending() {
        String dm = MemberEnum.values()[0].getDirectChannelId();
        for (String type : new String[]{"D", "G"}) {
            bot();
            server.expect(requestTo(endsWith("/channels/" + dm)))
                    .andRespond(withSuccess(JSON.createObjectNode().put("id", dm).put("type", type)
                            .put("delete_at", 0).put("name", "other__" + BOT).toString(), MediaType.APPLICATION_JSON));
        }
        for (String target : new String[]{HotdealDigest.CHANNEL, dm, dm}) {
            assertThatThrownBy(() -> api.sendHotdealDirect("private", target))
                    .isInstanceOf(MattermostUnconfirmedException.class);
        }
        server.verify();
        verifyNoInteractions(reset);
    }

    @Test
    void mismatchedReadbackAndRejectionDoNotTriggerGlobalResetOrASecondPost() {
        bot();
        server.expect(requestTo(endsWith("/api/v4/posts"))).andRespond(withStatus(HttpStatus.CREATED)
                .contentType(MediaType.APPLICATION_JSON).body(post().toString()));
        server.expect(requestTo(endsWith(POST))).andRespond(withSuccess(post().put("channel_id","other").toString(),
                MediaType.APPLICATION_JSON));
        bot();
        server.expect(requestTo(endsWith("/api/v4/posts"))).andRespond(withStatus(HttpStatus.FORBIDDEN));
        assertThatThrownBy(() -> api.sendHotdealChannel("digest")).isInstanceOf(MattermostUnconfirmedException.class);
        assertThatThrownBy(() -> api.sendHotdealChannel("digest")).isInstanceOf(HttpClientErrorException.Forbidden.class);
        verifyNoInteractions(reset);
        server.verify();
    }

    @Test
    void tokenForAnotherUserAndUnsafeIdsCannotPostOrDelete() {
        server.expect(requestTo(endsWith("/users/me")))
                .andRespond(withSuccess("{\"id\":\"other\",\"is_bot\":true,\"delete_at\":0}",MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> api.sendHotdealChannel("digest")).isInstanceOf(IllegalStateException.class);
        assertThat(api.removeHotdealDigest("../posts/x","digest",QUEUED,QUEUED+60000)).isEqualTo(PROTECTED);
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"edit_at", "is_pinned", "channel_id", "user_id", "message", "root_id", "id", "type",
            "delete_at", "reply_count", "last_reply_at", "reply", "more", "unknown", "unexpected_time", "file_ids", "reaction"})
    void leavesOtherContentAndIncompleteEvidenceUntouched(String fault) {
        bot();
        ObjectNode root = post();
        switch (fault) {
            case "edit_at", "reply_count", "last_reply_at", "delete_at" -> root.put(fault, 1);
            case "is_pinned" -> root.put(fault,true);
            case "unknown" -> root.remove("is_pinned");
            case "unexpected_time" -> root.put("create_at", QUEUED - 3600_000L);
            case "file_ids" -> root.putArray(fault).add("file");
            case "reaction" -> root.putObject("metadata").putArray("reactions").add("like");
            case "reply", "more" -> { }
            default -> root.put(fault,"other");
        }
        thread(root, fault);
        assertThat(api.removeHotdealDigest(ID,"digest",QUEUED,QUEUED+60000)).isEqualTo(PROTECTED);
        verifyNoInteractions(reset);
        server.verify();
    }

    @Test
    void usesActualPostAgeThenRequiresConfirmedRemoval() {
        bot();
        thread(post(),"");
        bot();
        thread(post(),"");
        server.expect(requestTo(endsWith(POST))).andExpect(method(HttpMethod.DELETE))
                .andRespond(withSuccess("{\"status\":\"OK\"}", MediaType.APPLICATION_JSON));
        assertThat(api.removeHotdealDigest(ID,"digest",QUEUED,QUEUED+4999)).isEqualTo(TOO_RECENT);
        assertThat(api.removeHotdealDigest(ID,"digest",QUEUED,QUEUED+5000)).isEqualTo(REMOVED);
        verifyNoInteractions(reset);
        server.verify();
    }

    @Test
    void handlesOnlyExplicitPostNotFoundAndNeverCountsAmbiguityAsDeletion() {
        for (String error : new String[]{"app.post.get.app_error", "api.route.not_found"}) {
            bot();
            server.expect(requestTo(endsWith(POST + "/thread?perPage=2"))).andRespond(withStatus(HttpStatus.NOT_FOUND)
                    .contentType(MediaType.APPLICATION_JSON).body("{\"id\":\"" + error + "\"}"));
        }
        bot();
        thread(post(),"");
        server.expect(requestTo(endsWith(POST))).andExpect(method(HttpMethod.DELETE))
                .andRespond(withSuccess("{}",MediaType.APPLICATION_JSON));
        assertThat(api.removeHotdealDigest(ID,"digest",QUEUED,QUEUED+60000)).isEqualTo(MISSING);
        assertThatThrownBy(() -> api.removeHotdealDigest(ID,"digest",QUEUED,QUEUED+60000))
                .isInstanceOf(HttpClientErrorException.NotFound.class);
        assertThatThrownBy(() -> api.removeHotdealDigest(ID,"digest",QUEUED,QUEUED+60000))
                .isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(reset);
        server.verify();
    }
}
