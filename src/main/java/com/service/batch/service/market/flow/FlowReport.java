package com.service.batch.service.market.flow;

import com.service.batch.service.ReportCache;
import com.service.batch.service.market.flow.FlowSnapshot.Stock;
import com.service.batch.service.market.flow.FlowStore.Day;
import com.service.batch.service.market.flow.FlowStore.Entry;
import com.service.batch.service.webhook.api.vo.WebhookEnum;
import com.service.batch.utils.MattermostTable;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.text.Normalizer;
import java.time.Duration;
import java.util.*;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;

import static com.service.batch.utils.MattermostTable.Column.left;
import static com.service.batch.utils.MattermostTable.Column.right;

@Slf4j
@Service
public class FlowReport {
    enum Investor {
        RETAIL("개인", Stock::retail), FOREIGN("외국인", Stock::foreignNet),
        INSTITUTION("기관", Stock::institution), PENSION("기금(한투)", Stock::pension),
        PRIVATE("사모펀드", Stock::privateFund);

        final String label;
        private final ToLongFunction<Stock> amount;

        Investor(String label, ToLongFunction<Stock> amount) {
            this.label = label;
            this.amount = amount;
        }

        long net(Stock stock) { return amount.applyAsLong(stock); }
    }

    private final FlowStore store;
    private final boolean published;
    private final Set<String> destinations;
    private final ReportCache<String> cache = new ReportCache<>(128, Duration.ofSeconds(45));

    public FlowReport(FlowStore store, KisSettings settings,
                      @Value("${stock.flow.publish:}") Boolean published,
                      @Value("${stock.flow.channels:bot,bob}") String channels) {
        this.store = store;
        this.published = published != null ? published : settings.configured();
        this.destinations = Arrays.stream(channels.split(",")).map(String::strip)
                .filter(channel -> !channel.isEmpty()).collect(Collectors.toUnmodifiableSet());
    }

    public String render(WebhookEnum command, String input, String destination) {
        String args = Normalizer.normalize(input, Normalizer.Form.NFKC).strip();
        if (command == WebhookEnum.COMMAND_215) {
            if (args.isBlank() || args.length() > 100) return "사용법 `$수급 삼성전자` 또는 `$수급 005930`";
            args = FlowSnapshot.key(args);
        } else if (command == WebhookEnum.COMMAND_216) {
            if (!args.isEmpty() && !args.equals("강도")
                    && (!args.matches("[1-9][0-9]{0,2}") || Integer.parseInt(args) > 500)) {
                return "사용법 `$개미지표` · `$개미지표 120` (선정일 1~500개) · `$개미지표 강도`";
            }
        } else if (!args.isEmpty()) {
            return "사용법 `" + command.getKoreanName() + "` (추가 입력 없이 사용)";
        }
        if (!published) return "수급 데이터의 채널 조회가 아직 활성화되지 않았습니다.";
        if (destination == null || !destinations.contains(destination))
            return "이 채널에서는 수급 결과를 제공하지 않습니다.";
        String query = args;
        try {
            String key = store.generation() + "/" + command.name() + "/" + query;
            return cache.get(key, () -> store.consistent(() -> report(command, query)));
        } catch (RuntimeException error) {
            log.warn("Stock flow report failed command={} cause={}", command, error.getClass().getSimpleName());
            return "수급 데이터를 조회할 수 없습니다. 잠시 후 다시 시도해 주세요.";
        }
    }

    private String report(WebhookEnum command, String args) {
        var days = store.days();
        if (days.isEmpty()) return "아직 확정된 수급 데이터가 없습니다.";
        if (days.stream().anyMatch(d -> !KisSettings.SOURCE.equals(d.source())))
            return "기존 수급 이력의 출처가 다릅니다. 한국투자증권 자료를 분리해 주세요.";
        var day = days.getFirst();
        return switch (command) {
            case COMMAND_210 -> ranking(day, Investor.RETAIL);
            case COMMAND_211 -> ranking(day, Investor.FOREIGN);
            case COMMAND_212 -> ranking(day, Investor.INSTITUTION);
            case COMMAND_213 -> ranking(day, Investor.PENSION);
            case COMMAND_214 -> ranking(day, Investor.PRIVATE);
            case COMMAND_215 -> history(days, args);
            case COMMAND_216 -> FlowPerformance.render(store, days,
                    args.isEmpty() || args.equals("강도") ? 60 : Integer.parseInt(args), args.equals("강도"));
            case COMMAND_217 -> FlowSignals.streaks(store, days);
            case COMMAND_218, COMMAND_219 -> FlowSignals.unusual(store, days, command == WebhookEnum.COMMAND_218);
            default -> throw new IllegalArgumentException("Unsupported flow command");
        };
    }

    static String title(String subject, Day day) {
        return "**" + subject + "**\n코스피 · KRX · " + day.date() + " 기준 · 한투 순매수(억원)";
    }

    static String amount(long won) { return amount(BigInteger.valueOf(won)); }

    static String amount(BigInteger won) {
        if (won.signum() == 0) return "0";
        if (won.abs().compareTo(BigInteger.valueOf(1_000_000)) < 0)
            return (won.signum() > 0 ? "+" : "") + new BigDecimal(won, 8).stripTrailingZeros().toPlainString();
        return String.format(Locale.US, "%+,.2f", new BigDecimal(won, 8)).replaceFirst("\\.00$", "");
    }

    private String ranking(Day day, Investor investor) {
        var top = store.entries(day.number(), day.number()).stream().map(Entry::stock)
                .filter(s -> investor.net(s) > 0)
                .sorted(Comparator.comparingLong(investor::net).reversed().thenComparing(Stock::code))
                .limit(10).toList();
        String heading = title(investor.label + " 순매수 상위", day);
        if (top.isEmpty()) return heading + "\n순매수 종목이 없습니다.";
        var table = new MattermostTable(right("순위"), left("종목"), right("순매수"), right("등락률"));
        int rank = 0;
        for (Stock stock : top) {
            table.row(++rank, stock.name(), amount(investor.net(stock)), change(stock));
        }
        return table.render(heading, "종목별 이력 → `$수급 삼성전자`");
    }

    static String change(Stock stock) {
        return stock.priceRatio() == null ? "미확인" :
                String.format(Locale.US, "%+.2f%%", (stock.priceRatio().doubleValue() - 1) * 100);
    }

    private String history(List<Day> days, String query) {
        Day day = days.getFirst();
        var universe = store.entries(day.number(), day.number()).stream().map(Entry::stock).toList();
        var matches = universe.stream().filter(s -> s.code().equals(query)).toList();
        if (matches.isEmpty()) matches = universe.stream().filter(s -> FlowSnapshot.key(s.name()).equals(query)).toList();
        if (matches.isEmpty()) matches = universe.stream().filter(s -> FlowSnapshot.key(s.name()).contains(query)).toList();
        if (matches.isEmpty()) return "최근 수집한 코스피 수급 자료에서 종목을 찾지 못했습니다.";
        if (matches.size() > 1) {
            var out = new StringBuilder("종목코드로 다시 조회해 주세요.");
            matches.stream().limit(5).forEach(s -> out.append("\n").append(MattermostTable.text(s.name()))
                    .append(" · `$수급 ").append(s.code()).append("`"));
            return out.toString();
        }
        Stock target = matches.getFirst();
        String heading = title(MattermostTable.text(target.name()) + " (" + target.code() + ") 수급", day);
        var entries = store.history(day.number(), target.code());
        var table = new MattermostTable(left("거래일"), right("개인"), right("외국인"), right("기관"));
        var detail = new MattermostTable(left("기관 세부"), right("기금(한투)"), right("사모펀드"));
        Map<Investor, BigInteger> total = new EnumMap<>(Investor.class);
        for (var entry : entries) {
            var date = days.get(day.number() - entry.session()).date().toString().substring(5);
            Stock stock = entry.stock();
            table.row(date, amount(stock.retail()), amount(stock.foreignNet()), amount(stock.institution()));
            detail.row(date, amount(stock.pension()), amount(stock.privateFund()));
            for (var investor : Investor.values())
                total.merge(investor, BigInteger.valueOf(investor.net(stock)), BigInteger::add);
        }
        String period = entries.size() + "일 합계";
        table.row(period, amount(total.get(Investor.RETAIL)), amount(total.get(Investor.FOREIGN)), amount(total.get(Investor.INSTITUTION)));
        detail.row(period, amount(total.get(Investor.PENSION)), amount(total.get(Investor.PRIVATE)));
        return table.render(heading, detail.render()) + "\n\n최근 5거래일 중 " + entries.size() + "일 확인 · 기관 세부는 합산 제외";
    }
}
