package com.service.batch.service.market.flow;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.Flow;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class KisHttpTest {
    @Test
    @SuppressWarnings("unchecked")
    void sendsCredentialsOnlyToBrokerAndUsesReadOnlyMarketEndpoints() throws Exception {
        var client = mock(HttpClient.class);
        var settings = new KisSettings("test-app", "test-secret", 2500, 2);
        var response = (HttpResponse<byte[]>) mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn("{\"rt_cd\":\"0\"}".getBytes(StandardCharsets.UTF_8));
        when(response.headers()).thenReturn(HttpHeaders.of(Map.of(), (k,v) -> true));
        var requests = new java.util.ArrayList<HttpRequest>();
        when(client.send(any(), any(HttpResponse.BodyHandler.class))).thenAnswer(inv -> {
            requests.add(inv.getArgument(0));
            return response;
        });
        var http = new KisHttp(client);
        http.request(KisHttp.Api.TOKEN, Map.of(), settings, "");
        for (var api : new KisHttp.Api[]{KisHttp.Api.INDEX, KisHttp.Api.FLOW, KisHttp.Api.PRICE})
            http.request(api, Map.of("FID_INPUT_ISCD", "005930"), settings, "user-token");
        http.master();
        var auth = requests.getFirst();
        assertThat(auth.method()).isEqualTo("POST");
        assertThat(auth.uri().toString()).isEqualTo("https://openapi.koreainvestment.com:9443/oauth2/tokenP");
        var bytes = new ByteArrayOutputStream();
        auth.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
            public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            public void onNext(ByteBuffer b) {
                byte[] chunk = new byte[b.remaining()];
                b.get(chunk);
                bytes.writeBytes(chunk);
            }
            public void onError(Throwable error) { throw new AssertionError(error); }
            public void onComplete() {}
        });
        var grant = new ObjectMapper().readTree(bytes.toByteArray());
        assertThat(grant.path("grant_type").asText()).isEqualTo("client_credentials");
        assertThat(grant.path("appkey").asText()).isEqualTo("test-app");
        assertThat(grant.path("appsecret").asText()).isEqualTo("test-secret");
        assertThat(requests.subList(1,4)).extracting(r -> r.headers().firstValue("tr_id").orElseThrow())
                .containsExactly("FHKUP03500100","FHPTJ04160001","FHKST03010100");
        for (var request : requests.subList(1,4)) {
            assertThat(request.method()).isEqualTo("GET");
            assertThat(request.uri().toString()).startsWith("https://openapi.koreainvestment.com:9443/uapi/domestic-stock/v1/quotations/")
                    .endsWith("?FID_INPUT_ISCD=005930");
            assertThat(request.headers().firstValue("appkey")).contains("test-app");
            assertThat(request.headers().firstValue("appsecret")).contains("test-secret");
            assertThat(request.headers().firstValue("custtype")).contains("P");
            assertThat(request.headers().firstValue("authorization")).contains("Bearer user-token");
        }
        assertThat(requests.getLast().uri().getHost()).isEqualTo("new.real.download.dws.co.kr");
        assertThat(requests.getLast().headers().map()).isEmpty();
    }
}
