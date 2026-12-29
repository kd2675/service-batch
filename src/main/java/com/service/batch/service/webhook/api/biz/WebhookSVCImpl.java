package com.service.batch.service.webhook.api.biz;


import com.service.batch.database.crawling.entity.NewsEntity;
import com.service.batch.hotdeal.HotdealCommands;
import com.service.batch.service.market.IndexReport;
import com.service.batch.service.market.flow.FlowReport;
import com.service.batch.service.market.MarketIndex;
import com.service.batch.service.lotto.biz.LottoService;
import com.service.batch.service.news.search.RecentNewsQuery;
import com.service.batch.service.market.MarketReport;
import com.service.batch.service.market.StockReport;
import com.service.batch.service.news.search.NewsTrends;
import com.service.batch.service.news.search.RecentNewsSearch;
import com.service.batch.service.webhook.api.dto.WebhookDTO;
import com.service.batch.service.webhook.api.vo.WebhookEnum;
import com.service.batch.utils.MattermostFeeds;
import com.service.batch.utils.MattermostUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClientException;

import java.text.Normalizer;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.function.Supplier;

@RequiredArgsConstructor
@Service
@Slf4j
public class WebhookSVCImpl implements WebhookCMD, WebhookSVC {
    private static final int MAX_RPS_PARTICIPANTS = 100;
    private static final List<String> RPS_MOVES = List.of("가위", "바위", "보");
    private final MattermostUtil mattermostUtil;

    private final MusicSVC musicSVC;

    private final RecentNewsSearch recentNewsSearch;
    private final LottoService lottoService;
    private final IndexReport indexReport;
    private final MarketReport market;
    private final StockReport stock;
    private final NewsTrends trends;
    private final FlowReport flow;
    private final HotdealCommands hotdeals;

    @Override
    public void notRun(WebhookDTO webhookDTO){
        mattermostUtil.sendWebhookChannel("잘못된 입력입니다. 설명을 보시려면 [$c]를 입력해주세요", webhookDTO);
    }

    @Override
    public void cmdCall(WebhookDTO webhookDTO) {
        String text = Objects.toString(webhookDTO.getText(), "").replaceAll("\\p{Zs}", " ").strip();
        String[] parts = text.split("\\s+", 2);
        Optional<WebhookEnum> command = WebhookEnum.find(parts[0]);
        if (command.isEmpty()) {
            notRun(webhookDTO);
            return;
        }

        String input = parts.length == 2 ? parts[1] : "";
        String arguments = switch (command.get()) {
            case COMMAND_201, COMMAND_202, COMMAND_203, COMMAND_207, COMMAND_208, COMMAND_209,
                 COMMAND_220, COMMAND_221, COMMAND_222, COMMAND_302, COMMAND_500, COMMAND_501 ->
                    Normalizer.normalize(input, Normalizer.Form.NFKC).replaceAll("\\s+", " ");
            default -> input;
        };
        webhookDTO.setText(parts.length == 2 ? parts[0] + " " + arguments : parts[0]);
        Consumer<WebhookDTO> handler = switch (command.get()) {
            case COMMAND -> this::help;
            case COMMAND_100 -> this::time;
            case COMMAND_101 -> this::uptime;
            case COMMAND_200 -> this::news;
            case COMMAND_223 -> request -> news(request, WebhookEnum.COMMAND_223);
            case COMMAND_201 -> request -> mattermostUtil.sendWebhookChannel(indexReport.render(MarketIndex.KOSPI, arguments), request);
            case COMMAND_208 -> request -> mattermostUtil.sendWebhookChannel(indexReport.render(MarketIndex.NASDAQ, arguments), request);
            case COMMAND_209 -> request -> mattermostUtil.sendWebhookChannel(indexReport.render(MarketIndex.VIX, arguments), request);
            case COMMAND_220 -> request -> mattermostUtil.sendWebhookChannel(indexReport.render(MarketIndex.VKOSPI, arguments), request);
            case COMMAND_221, COMMAND_222 -> request -> {
                var index = command.get() == WebhookEnum.COMMAND_222 ? MarketIndex.KR_SENTIMENT : MarketIndex.US_SENTIMENT;
                String period = arguments;
                // Only country-neutral aliases accept an explicit market before the period.
                String name = Normalizer.normalize(parts[0], Normalizer.Form.NFKC);
                if (Set.of("$공포지수", "$공포", "$공포탐욕지수", "$공포탐욕").contains(name)) {
                    if (name.equals("$공포")) period = period.replaceFirst("^탐욕지수(?: |$)", "");
                    String[] params = period.split(" ", 2);
                    var selected = switch (params[0].toUpperCase(Locale.ROOT)) {
                        case "한국", "국내", "코스피", "KOSPI" -> MarketIndex.KR_SENTIMENT;
                        case "미국", "US" -> MarketIndex.US_SENTIMENT;
                        case "VKOSPI" -> MarketIndex.VKOSPI;
                        case "VIX" -> MarketIndex.VIX;
                        default -> null;
                    };
                    if (selected != null) {
                        index = selected;
                        period = params.length == 2 ? params[1] : "";
                    }
                }
                mattermostUtil.sendWebhookChannel(indexReport.render(index, period), request);
            };
            case COMMAND_202 -> request -> mattermostUtil.sendWebhookChannel(
                    arguments.isEmpty() ? market.exchange() : market.convert(arguments), request);
            case COMMAND_203 -> request -> mattermostUtil.sendWebhookChannel(stock.render(arguments), request);
            case COMMAND_210, COMMAND_211, COMMAND_212, COMMAND_213, COMMAND_214,
                 COMMAND_215, COMMAND_216, COMMAND_217, COMMAND_218, COMMAND_219 ->
                    request -> mattermostUtil.sendWebhookChannel(flow.render(command.get(), arguments, request.getWebhookType()), request);
            case COMMAND_204 -> noArgs(parts[0], arguments, trends::issues);
            case COMMAND_205 -> noArgs(parts[0], arguments, trends::rising);
            case COMMAND_206 -> noArgs(parts[0], arguments, market::gold);
            case COMMAND_207 -> request -> mattermostUtil.sendWebhookChannel(
                    arguments.isEmpty() ? market.movers() : market.movers(arguments), request);
            case COMMAND_600, COMMAND_602, COMMAND_603, COMMAND_604, COMMAND_605 ->
                    request -> hotdeals.execute(command.get(), arguments, request);
            case COMMAND_501 -> request -> mattermostUtil.sendWebhookChannel(Dice.roll(arguments), request);
            case COMMAND_300 -> musicSVC::music;
            case COMMAND_301 -> musicSVC::musicSearch;
            case COMMAND_302 -> musicSVC::musicPlay;
            case COMMAND_500 -> request -> rockScissorsPaper(request, arguments);
            case COMMAND_800 -> arguments.isBlank() ? lottoService::checkBob
                    : request -> mattermostUtil.sendWebhookChannel("사용법 `$로또` (추가 입력 없이 사용)", request);
        };
        handler.accept(webhookDTO);
    }

    private Consumer<WebhookDTO> noArgs(String command, String arguments, Supplier<String> report) {
        return request -> mattermostUtil.sendWebhookChannel(arguments.isBlank() ? report.get()
                : "사용법 `" + command + "` (추가 입력 없이 사용)", request);
    }

    private void rockScissorsPaper(WebhookDTO webhookDTO, String arguments) {
        int participants;
        try {
            participants = Integer.parseInt(arguments);
        } catch (NumberFormatException e) {
            participants = 0;
        }
        if (participants < 1 || participants > MAX_RPS_PARTICIPANTS) {
            mattermostUtil.sendWebhookChannel("사용법 `$rsp 인원수` (1~" + MAX_RPS_PARTICIPANTS + "명), 예시 `$rsp 4`", webhookDTO);
            return;
        }

        StringBuilder result = new StringBuilder("가위바위보 결과 (" + participants + "명)");
        for (int number = 1; number <= participants; number++) {
            int choice = ThreadLocalRandom.current().nextInt(RPS_MOVES.size());
            result.append('\n').append(number).append("번 ").append(RPS_MOVES.get(choice));
        }
        mattermostUtil.sendWebhookChannel(result.toString(), webhookDTO);
    }

    @Transactional(readOnly = true)
    @Override
    public void news(WebhookDTO webhookDTO) {
        news(webhookDTO, WebhookEnum.COMMAND_200);
    }

    private void news(WebhookDTO webhookDTO, WebhookEnum route) {
        String command = route.getKoreanName();
        boolean luxir = route == WebhookEnum.COMMAND_200;
        String engine = luxir ? "Luxir" : "OpenSearch";
        RecentNewsQuery query;
        try {
            query = RecentNewsQuery.parse(webhookDTO.getText());
        } catch (IllegalArgumentException e) {
            mattermostUtil.sendWebhookChannel("사용법 `" + command + " 검색어 또는 문장`, 페이지 지정은 `" + command + " \"검색어\" 0 5`"
                    + " (상위 " + RecentNewsQuery.MAX_WINDOW + "건, 페이지당 1~10건)", webhookDTO);
            return;
        }

        List<NewsEntity> newsEntities;
        String header = "**" + command.substring(1) + " · " + engine + "**";
        try {
            if (luxir) {
                var result = recentNewsSearch.luxir(query);
                String mode = switch (result.mode()) {
                    case "hybrid" -> "키워드 + 의미 검색";
                    case "bm25_fallback" -> "의미 검색을 사용할 수 없어 키워드만 사용";
                    default -> "키워드 검색";
                };
                header += " · " + mode + (result.syncing() ? " · 동기화 중 (일부 결과)" : "");
                newsEntities = result.articles();
            } else {
                newsEntities = recentNewsSearch.openSearch(query);
            }
        } catch (RestClientException e) {
            log.warn("News search API unavailable for {}: {}", command, e.getClass().getSimpleName());
            String alternative = (luxir ? WebhookEnum.COMMAND_223 : WebhookEnum.COMMAND_200).getKoreanName();
            mattermostUtil.sendWebhookChannel(engine + " 검색을 현재 사용할 수 없습니다. 다른 엔진으로 검색하려면 `"
                    + alternative + " 검색어`를 입력해 주세요.", webhookDTO);
            return;
        }
        String body = newsEntities.isEmpty() ? "검색된 기사가 없습니다." : MattermostFeeds.news(newsEntities);
        mattermostUtil.sendWebhookChannel(header + "\n\n" + body, webhookDTO);
    }

    @Override
    public void help(WebhookDTO webhookDTO) {
        String[] parts = Objects.toString(webhookDTO.getText(), "").strip().split("\\s+", 2);
        mattermostUtil.sendWebhookChannel(WebhookHelp.render(parts.length == 2 ? parts[1] : ""), webhookDTO);
    }

    @Override
    public void time(WebhookDTO webhookDTO) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime target =
                LocalDateTime.of(
                        now.getYear(),
                        now.getMonth(),
                        now.getDayOfMonth(),
                        18,
                        0,
                        0
                );

        if (now.isBefore(target)) {
            Duration between = Duration.between(now, target);
            long seconds = between.getSeconds();
            long minute = seconds / 60;
            seconds = seconds % 60;
            long hour = minute / 60;
            minute = minute % 60;

            LocalDateTime localDateTime =
                    LocalDateTime.of(
                            now.getYear(),
                            now.getMonth(),
                            now.getDayOfMonth(),
                            Long.valueOf(hour).intValue(),
                            Long.valueOf(minute).intValue(),
                            Long.valueOf(seconds).intValue()
                    );

            String fullTime =
                    localDateTime.format(DateTimeFormatter.ofPattern("HH:mm:ss"));

            String partTime =
                    localDateTime.minusHours(1)
                            .minusMinutes(30)
                            .format(DateTimeFormatter.ofPattern("HH:mm:ss"));

            StringBuilder str = new StringBuilder();
            str.append(fullTime)
                    .append(" 남았습니다.");

            mattermostUtil.sendWebhookChannel(str.toString(), webhookDTO);
        } else {
            mattermostUtil.sendWebhookChannel("퇴근하세요", webhookDTO);
        }
    }

    @Override
    public void uptime(WebhookDTO webhookDTO) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime target =
                LocalDateTime.of(
                        now.getYear(),
                        now.getMonth(),
                        now.getDayOfMonth(),
                        8,
                        30,
                        0
                );

        if (now.isAfter(target)) {
            Duration between = Duration.between(target, now);
            long seconds = between.getSeconds();
            long minute = seconds / 60;
            seconds = seconds % 60;
            long hour = minute / 60;
            minute = minute % 60;

            String format =
                    LocalDateTime.of(
                            now.getYear(),
                            now.getMonth(),
                            now.getDayOfMonth(),
                            Long.valueOf(hour).intValue(),
                            Long.valueOf(minute).intValue(),
                            Long.valueOf(seconds).intValue()
                    ).format(DateTimeFormatter.ofPattern("HH:mm:ss"));

            mattermostUtil.sendWebhookChannel(format + " 지났습니다.", webhookDTO);
        } else {
            mattermostUtil.sendWebhookChannel("출근하세요", webhookDTO);
        }
    }
}
