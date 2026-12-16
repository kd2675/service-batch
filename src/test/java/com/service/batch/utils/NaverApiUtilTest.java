package com.service.batch.utils;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class NaverApiUtilTest {
    @Test
    void usesInjectedKeys() {
        var client = new RestTemplate();
        var server = MockRestServiceServer.bindTo(client).build();
        server.expect(header("X-NCP-APIGW-API-KEY-ID", "test-id"))
                .andExpect(header("X-NCP-APIGW-API-KEY", "test-key"))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        new NaverApiUtilImpl(client, "test-id", "test-key").conn("news", "test", 10, 1, "date");
        server.verify();
    }

    @ParameterizedTest
    @CsvSource({"'',test-key", "test-id,''", "' ',' '"})
    void neverSendsPartialCredentials(String id, String secret) {
        var client = new RestTemplate();
        var server = MockRestServiceServer.bindTo(client).build();
        assertThatThrownBy(() -> new NaverApiUtilImpl(client, id, secret).conn("news", "test", 10, 1, "date"))
                .isInstanceOf(IllegalStateException.class).hasMessageNotContaining("test-key");
        server.verify();
    }
}
