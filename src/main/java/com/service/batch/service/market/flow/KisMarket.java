package com.service.batch.service.market.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.service.batch.service.market.flow.FlowWorkStore.Target;
import com.service.batch.service.market.flow.KisHttp.Api;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

final class KisMarket {
    private static final DateTimeFormatter DATE = DateTimeFormatter.BASIC_ISO_DATE;
    private final KisSession session;

    KisMarket(KisSession session) {
        this.session = session;
    }

    Map<String,String> members(LocalDate day) {
        return KisMaster.read(session.master(), day);
    }

    NavigableMap<LocalDate, BigDecimal> calendar(LocalDate first, LocalDate end) {
        var index = new TreeMap<LocalDate, BigDecimal>();
        var rows = chart(Api.INDEX, "0001", first.minusDays(14), end);
        rows.forEach((day, row) -> {
            BigDecimal close = new BigDecimal(required(row, "bstp_nmix_prpr"));
            if (close.signum() <= 0 || close.scale() > 6) throw new IllegalStateException("Invalid KOSPI close");
            index.put(day, close);
        });
        if (index.isEmpty() || !index.firstKey().isBefore(first))
            throw new IllegalStateException("Missing previous KOSPI session");
        return index;
    }

    // Ascending dated targets for one stock share their investor and price responses.
    Map<LocalDate, FlowSnapshot.Stock> collect(List<Target> targets) {
        String code = targets.getFirst().code();
        LocalDate end = targets.getLast().day();
        var flows = investor(code, targets.getFirst().day(), end);
        var prices = chart(Api.PRICE, code, targets.getFirst().previous(), end);
        var result = new TreeMap<LocalDate, FlowSnapshot.Stock>();
        for (Target t : targets) {
            JsonNode flow = flows.get(t.day());
            JsonNode chart = prices.get(t.day());
            if (flow == null || chart == null)
                throw new IllegalStateException("Incomplete KIS session " + t.day() + " " + code);
            long volume = number(flow, "acml_vol");
            long turnover = turnover(flow, chart, volume);
            long close = number(chart, "stck_clpr");
            if (close <= 0) throw new IllegalStateException("Invalid KIS close " + code);
            long previous = prices.containsKey(t.previous()) ? number(prices.get(t.previous()), "stck_clpr") : 0;
            BigDecimal ratio = volume == 0 || previous <= 0 ? null : BigDecimal.valueOf(close)
                    .divide(BigDecimal.valueOf(previous), 12, RoundingMode.HALF_UP);
            var stock = new FlowSnapshot.Stock(code, t.name(), ratio, turnover, net(flow, "prsn"),
                    net(flow, "frgn"), net(flow, "orgn"), net(flow, "fund"), net(flow, "pe_fund"));
            stock.validate();
            result.put(t.day(), stock);
        }
        return result;
    }

    // KIS documents the flow total in millions, but the published sample uses won.
    // The KRX daily chart gives the exact amount in won. Reject incompatible sessions.
    private static long turnover(JsonNode flow, JsonNode chart, long volume) {
        long won = number(chart, "acml_tr_pbmn");
        long reported = number(flow, "acml_tr_pbmn");
        if (volume < 0 || won < 0 || reported < 0 || (volume == 0) != (won == 0))
            throw new IllegalStateException("Invalid KIS volume or turnover");
        if (reported != won && Math.abs(Math.multiplyExact(reported, 1_000_000L) - won) >= 1_000_000L)
            throw new IllegalStateException("KIS turnover mismatch between investor and price feeds");
        if (volume > 0) {
            long low = number(flow, "stck_lwpr");
            long high = number(flow, "stck_hgpr");
            if (low <= 0 || high < low || won < Math.multiplyExact(low, volume) || won > Math.multiplyExact(high, volume))
                throw new IllegalStateException("KIS turnover outside raw price bounds");
        }
        return won;
    }

    private Map<LocalDate,JsonNode> investor(String code, LocalDate first, LocalDate end) {
        var rows = new TreeMap<LocalDate,JsonNode>();
        // Page by the explicit reference date. No assumed number of rows per response.
        for (LocalDate cursor = end; !cursor.isBefore(first); ) {
            var body = session.get(Api.FLOW, Map.of("FID_COND_MRKT_DIV_CODE", "J", "FID_INPUT_ISCD", code,
                    "FID_INPUT_DATE_1", DATE.format(cursor), "FID_ORG_ADJ_PRC", "0", "FID_ETC_CLS_CODE", "1"));
            checkCode(body, code);
            LocalDate oldest = append(body, first, cursor, rows);
            if (oldest == null || !oldest.isAfter(first)) break;
            cursor = oldest.minusDays(1);
        }
        return rows;
    }

    private Map<LocalDate,JsonNode> chart(Api api, String code, LocalDate first, LocalDate end) {
        var rows = new TreeMap<LocalDate,JsonNode>();
        // The index and stock charts cap responses at 50 and 100 records respectively.
        int days = api == Api.INDEX ? 50 : 100;
        for (LocalDate cursor = end; !cursor.isBefore(first); ) {
            LocalDate start = cursor.minusDays(days - 1);
            if (start.isBefore(first)) start = first;
            var params = new TreeMap<String,String>();
            params.put("FID_COND_MRKT_DIV_CODE", api == Api.INDEX ? "U" : "J");
            params.put("FID_INPUT_ISCD", code);
            params.put("FID_INPUT_DATE_1", DATE.format(start));
            params.put("FID_INPUT_DATE_2", DATE.format(cursor));
            params.put("FID_PERIOD_DIV_CODE", "D");
            if (api == Api.PRICE) params.put("FID_ORG_ADJ_PRC", "0"); // adjusted closes
            var body = session.get(api, params);
            if (api == Api.PRICE) checkCode(body, code);
            append(body, start, cursor, rows);
            cursor = start.minusDays(1);
        }
        return rows;
    }

    private static void checkCode(JsonNode body, String code) {
        String returned = body.path("output1").path("stck_shrn_iscd").asText("").strip();
        if (!returned.isEmpty() && !returned.equals(code)) throw new IllegalStateException("KIS symbol mismatch");
    }

    private static LocalDate append(JsonNode body, LocalDate first, LocalDate end, Map<LocalDate,JsonNode> rows) {
        var data = body.path("output2");
        if (!data.isArray()) throw new IllegalStateException("Missing KIS daily rows");
        LocalDate last = null;
        for (JsonNode row : data) {
            String value = required(row, "stck_bsop_date");
            if (!value.matches("[0-9]{8}")) throw new IllegalStateException("Invalid KIS session date");
            LocalDate day = LocalDate.parse(value, DATE);
            if (day.isAfter(end) || last != null && !day.isBefore(last))
                throw new IllegalStateException("Invalid KIS trading session order");
            if (day.isBefore(first)) break;
            last = day;
            rows.put(day, row);
        }
        return last;
    }

    private static long net(JsonNode row, String investor) {
        return Math.multiplyExact(number(row, investor + "_ntby_tr_pbmn"), 1_000_000L);
    }

    private static long number(JsonNode row, String field) {
        String raw = required(row, field);
        if (!raw.matches("[+-]?[0-9]+")) throw new IllegalStateException("Invalid KIS field " + field);
        return Long.parseLong(raw);
    }

    private static String required(JsonNode row, String field) {
        var value = row.path(field);
        if (!value.isTextual() && !value.isNumber()) throw new IllegalStateException("Missing KIS field " + field);
        return value.asText().strip();
    }
}
