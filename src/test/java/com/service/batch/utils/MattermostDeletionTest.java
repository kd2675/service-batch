package com.service.batch.utils;

import com.service.batch.database.batch.repository.ResetPointREP;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.endsWith;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class MattermostDeletionTest {
    private final RestTemplate http = new RestTemplate();
    private final ResetPointREP resetPoints = mock(ResetPointREP.class);
    private final MattermostUtilImpl mattermost = new MattermostUtilImpl(http, resetPoints, mock(MattermostResetState.class),
            "http://mattermost.test/", "test-token");
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(http).build();

    @Test
    void aConfirmedMissingPostIsAlreadyDeleted() {
        server.expect(requestTo(endsWith("/api/v4/posts/missing"))).andExpect(method(HttpMethod.DELETE))
                .andRespond(withStatus(HttpStatus.NOT_FOUND).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"id\":\"app.post.get.app_error\"}"));

        assertThat(mattermost.delete("missing").getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verifyNoInteractions(resetPoints);
        server.verify();
    }

    @Test
    void unrelatedNotFoundStillFailsTheCleanup() {
        server.expect(requestTo(endsWith("/api/v4/posts/missing")))
                .andRespond(withStatus(HttpStatus.NOT_FOUND).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"id\":\"api.route.not_found\"}"));

        assertThatThrownBy(() -> mattermost.delete("missing")).isInstanceOf(HttpClientErrorException.NotFound.class);
        verify(resetPoints).save(any());
        server.verify();
    }
}
