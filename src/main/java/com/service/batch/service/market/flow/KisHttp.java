package com.service.batch.service.market.flow;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.stream.Collectors;

/** Production price feeds only. No account number, order endpoint or caller-supplied host. */
@Component
class KisHttp {
    private static final String HOST = "https://openapi.koreainvestment.com:9443";
    private static final URI MASTER = URI.create("https://new.real.download.dws.co.kr/common/master/kospi_code.mst.zip");
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private final HttpClient http;

    enum Api {
        TOKEN("", "/oauth2/tokenP"),
        INDEX("FHKUP03500100", "/uapi/domestic-stock/v1/quotations/inquire-daily-indexchartprice"),
        PRICE("FHKST03010100", "/uapi/domestic-stock/v1/quotations/inquire-daily-itemchartprice"),
        FLOW("FHPTJ04160001", "/uapi/domestic-stock/v1/quotations/investor-trade-by-stock-daily");

        final String tr;
        final String path;

        Api(String tr, String path) {
            this.tr = tr;
            this.path = path;
        }
    }

    KisHttp() {
        this(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8))
                .followRedirects(HttpClient.Redirect.NEVER).build());
    }

    KisHttp(HttpClient http) {
        this.http = http;
    }

    record Reply(int status, JsonNode body, String retryAfter) {
        @Override public String toString() { return "KIS HTTP " + status; }
    }

    Reply request(Api api, Map<String,String> params, KisSettings settings, String token)
            throws IOException, InterruptedException {
        var builder = HttpRequest.newBuilder().timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json; charset=utf-8");
        if (api == Api.TOKEN) {
            builder.uri(URI.create(HOST + api.path)).POST(HttpRequest.BodyPublishers.ofByteArray(
                    JSON.writeValueAsBytes(Map.of("grant_type", "client_credentials",
                            "appkey", settings.appKey, "appsecret", settings.secret))));
        } else {
            String query = params.entrySet().stream()
                    .map(p -> p.getKey() + "=" + URLEncoder.encode(p.getValue(), StandardCharsets.UTF_8))
                    .collect(Collectors.joining("&"));
            builder.uri(URI.create(HOST + api.path + "?" + query)).GET()
                    .header("authorization", "Bearer " + token).header("appkey", settings.appKey)
                    .header("appsecret", settings.secret).header("tr_id", api.tr).header("custtype", "P");
        }
        var response = http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        JsonNode body = null;
        try {
            body = JSON.readTree(response.body());
        } catch (IOException malformed) {
            if (response.statusCode() == 200) throw new IOException("Invalid KIS response");
        }
        return new Reply(response.statusCode(), body, response.headers().firstValue("Retry-After").orElse(""));
    }

    byte[] master() throws IOException, InterruptedException {
        // This is a separate public download. Never forward KIS credentials to the file host.
        var request = HttpRequest.newBuilder(MASTER).GET().timeout(Duration.ofSeconds(20)).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200 || response.body().length > 4_194_304)
            throw new IOException("Invalid KOSPI master response");
        return response.body();
    }
}
