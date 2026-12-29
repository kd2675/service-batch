package com.service.batch.utils;

import com.service.batch.utils.NaverApiUtil.Sort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class NaverApiUtilTest {
    private final RestTemplate client = new RestTemplate();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(client).build();
    private final NaverApiUtil api = new NaverApiUtilImpl(client, "test-id", "test-key");

    @Test
    void usesInjectedKeysAndBoundedRelevancePageAndIgnoresTotal() {
        server.expect(header("X-NCP-APIGW-API-KEY-ID", "test-id"))
                .andExpect(header("X-NCP-APIGW-API-KEY", "test-key"))
                .andExpect(requestTo("https://naverapihub.apigw.ntruss.com/search/v1/news"
                        + "?query=%EC%86%8D%EB%B3%B4&display=20&start=181&sort=sim"))
                .andRespond(withSuccess("{\"total\":200,\"items\":[{\"link\":\"https://test\"}]}", MediaType.APPLICATION_JSON));
        assertThat(api.news("속보", 181, Sort.SIM)).singleElement()
                .satisfies(item -> assertThat(item.getLink()).isEqualTo("https://test"));
        server.verify();
    }

    @ParameterizedTest
    @CsvSource({"'',test-key", "test-id,''", "' ',' '"})
    void neverSendsPartialCredentials(String id, String secret) {
        assertThatThrownBy(() -> new NaverApiUtilImpl(client, id, secret).news("test", 1, Sort.SIM))
                .isInstanceOf(IllegalStateException.class).hasMessageNotContaining("test-key");
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2, 182, 201, 901})
    void rejectsInvalidStartBeforeNetwork(int start) {
        assertThatThrownBy(() -> api.news("test", start, Sort.SIM)).isInstanceOf(IllegalArgumentException.class);
        server.verify();
    }

    @Test
    void doesNotRetryRateLimitedRequests() {
        server.expect(queryParam("sort", "date")).andExpect(queryParam("display", "20"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        assertThatThrownBy(() -> api.news("test", 1, Sort.DATE))
                .isInstanceOf(HttpClientErrorException.TooManyRequests.class);
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "{}", "{\"items\":null}"})
    void aBrokenUpstreamResponseDoesNotLookLikeAnEmptySuccessfulScan(String body) {
        server.expect(queryParam("start", "1")).andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> api.news("test", 1, Sort.SIM))
                .isInstanceOfAny(IllegalStateException.class, RestClientException.class);
        server.verify();
    }
}
