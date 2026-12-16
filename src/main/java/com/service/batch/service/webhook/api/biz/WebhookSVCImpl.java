package com.service.batch.service.webhook.api.biz;


import com.service.batch.database.crawling.entity.NewsEntity;
import com.service.batch.service.kospi.KospiReport;
import com.service.batch.service.lotto.biz.LottoService;
import com.service.batch.service.news.search.RecentNewsQuery;
import com.service.batch.service.market.MarketReport;
import com.service.batch.service.market.StockReport;
import com.service.batch.service.news.search.NewsTrends;
import com.service.batch.service.news.search.RecentNewsSearch;
import com.service.batch.service.webhook.api.dto.WebhookDTO;
import com.service.batch.service.webhook.api.vo.WebhookEnum;
import com.service.batch.service.webhook.api.vo.WebhookEnum.Category;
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
    private final KospiReport kospiReport;
    private final MarketReport market;
    private final StockReport stock;
    private final NewsTrends trends;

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
            case COMMAND_201, COMMAND_202, COMMAND_203, COMMAND_207, COMMAND_302, COMMAND_500, COMMAND_501 ->
                    Normalizer.normalize(input, Normalizer.Form.NFKC).replaceAll("\\s+", " ");
            default -> input;
        };
        webhookDTO.setText(parts.length == 2 ? parts[0] + " " + arguments : parts[0]);
        Consumer<WebhookDTO> handler = switch (command.get()) {
            case COMMAND -> this::help;
            case COMMAND_100 -> this::time;
            case COMMAND_101 -> this::uptime;
            case COMMAND_200 -> this::news;
            case COMMAND_201 -> request -> mattermostUtil.sendWebhookChannel(kospiReport.render(arguments), request);
            case COMMAND_202 -> request -> mattermostUtil.sendWebhookChannel(
                    arguments.isEmpty() ? market.exchange() : market.convert(arguments), request);
            case COMMAND_203 -> request -> mattermostUtil.sendWebhookChannel(stock.render(arguments), request);
            case COMMAND_204 -> noArgs(parts[0], arguments, trends::issues);
            case COMMAND_205 -> noArgs(parts[0], arguments, trends::rising);
            case COMMAND_206 -> noArgs(parts[0], arguments, market::gold);
            case COMMAND_207 -> request -> mattermostUtil.sendWebhookChannel(
                    arguments.isEmpty() ? market.movers() : market.movers(arguments), request);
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
        RecentNewsQuery query;
        try {
            query = RecentNewsQuery.parse(webhookDTO.getText());
        } catch (IllegalArgumentException e) {
            mattermostUtil.sendWebhookChannel("사용법 `$n 검색어 또는 문장`, 페이지 지정은 `$n \"검색어\" 0 5`"
                    + " (상위 " + RecentNewsQuery.MAX_WINDOW + "건, 페이지당 1~10건)", webhookDTO);
            return;
        }

        List<NewsEntity> newsEntities;
        try {
            newsEntities = recentNewsSearch.search(query);
        } catch (RestClientException e) {
            log.warn("News search API unavailable: {}", e.getClass().getSimpleName());
            mattermostUtil.sendWebhookChannel("뉴스 검색에 일시적으로 문제가 있습니다. 잠시 후 다시 시도해 주세요.", webhookDTO);
            return;
        }
        if (!newsEntities.isEmpty()) {
            mattermostUtil.sendWebhookChannel(convertNewsMattermostMessage(newsEntities), webhookDTO);
        } else {
            mattermostUtil.sendWebhookChannel("검색된 기사가 없습니다.", webhookDTO);
        }
    }

    private String convertNewsMattermostMessage(List<NewsEntity> entityList) {
        StringBuilder result = new StringBuilder();
        DateTimeFormatter dtf = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        String regexEmojis = "[\uD83C-\uDBFF\uDC00-\uDFFF]+";

        String header = "| 시각 | 제목 |\n";
        String line = "| :-:|:--: |\n";
//        String header = "| 시각 | 제목 | 시각 | 제목 |\n";
//        String line = "| :-:|:--:|:-:|:--: |\n";
        result.append(header)
                .append(line);


        Queue<NewsEntity> q = new LinkedList<>(entityList);
        while (!q.isEmpty()) {
            String content = "";
            for (int i = 0; i < 1; i++) {
                if (q.isEmpty()) {
                    break;
                }
                NewsEntity remove = q.remove();

                content += "| " + dtf.format(remove.getPubDate())
                        + " | " + "[" + remove.getTitle().replaceAll(regexEmojis, "")
                        .replace("[", "")
                        .replace("]", "")
                        .replace("♥", "")
                        .replace("|", "") + "]" + "(" + remove.getLink() + ")";
            }
            content += " |\n";
            result.append(content);
        }

        return result.toString();
    }

    @Override
    public void help(WebhookDTO webhookDTO) {
        Map<Category, List<WebhookEnum>> groups = new EnumMap<>(Category.class);
        for (WebhookEnum command : WebhookEnum.values()) {
            groups.computeIfAbsent(command.getCategory(), category -> new ArrayList<>()).add(command);
        }

        StringBuilder message = new StringBuilder();
        groups.forEach((category, commands) -> {
            if (!message.isEmpty()) message.append("\n\n");
            message.append("**").append(category.getTitle()).append("**\n");
            for (WebhookEnum command : commands) {
                message.append("\n- `").append(command.commandNames()).append("` · ").append(command.getValue());
                if (!command.getExamples().isEmpty()) {
                    message.append("  \n  예시 `").append(String.join("` · `", command.getExamples())).append("`");
                }
            }
        });
        mattermostUtil.sendWebhookChannel(message.toString(), webhookDTO);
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
