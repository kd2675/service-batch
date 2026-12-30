package com.service.batch.hotdeal;

import com.service.batch.cron.writer.MattermostOutbox;
import com.service.batch.service.webhook.api.dto.WebhookDTO;
import com.service.batch.service.webhook.api.vo.MemberEnum;
import com.service.batch.service.webhook.api.vo.WebhookEnum;
import com.service.batch.utils.MattermostTable;
import com.service.batch.utils.MattermostUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class HotdealCommands {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm");
    private final HotdealStore store;
    private final HotdealSettings settings;
    private final HotdealSubscriptions subscriptions;
    private final ObjectProvider<MattermostOutbox> outboxes;
    private final MattermostUtil messages;

    public void execute(WebhookEnum command, String arguments, WebhookDTO request) {
        boolean personal = switch (command) {
            case COMMAND_602, COMMAND_603, COMMAND_604 -> true;
            default -> false;
        };
        var member = MemberEnum.requester(request.getUserId());
        if (personal && member.isEmpty()) {
            messages.sendWebhookChannel("핫딜 알림은 봇과 연결된 본인 계정에서만 관리할 수 있습니다.", request);
            return;
        }
        String reply;
        try {
            String input = HotdealQuery.clean(arguments);
            reply = switch (command) {
                case COMMAND_600 -> search(input, request.getText());
                case COMMAND_605 -> input.isEmpty() ? status() : usage(command);
                case COMMAND_602 -> settings.isEnabled()
                        ? subscriptions.add(member.orElseThrow(), input) + "\n\n" + dmStatus()
                        : "핫딜 수집이 꺼져 있어 새 키워드 등록을 중지했습니다.";
                case COMMAND_603 -> subscriptions.remove(member.orElseThrow(), input);
                case COMMAND_604 -> subscriptions.list(member.orElseThrow(), input) + "\n\n" + dmStatus();
                default -> throw new IllegalArgumentException("Unknown hotdeal command");
            };
        } catch (IllegalArgumentException invalid) {
            reply = usage(command);
        } catch (DataAccessException | TransactionException unavailable) {
            log.warn("Hotdeal command unavailable command={} failure={}", command, unavailable.getClass().getSimpleName());
            reply = "핫딜 요청 결과를 확인하지 못했습니다. 잠시 후 다시 확인해 주세요.";
        }
        // All DB work has finished. Never retry a private reply in a shared channel.
        if (personal) messages.sendWebhookDirect(reply, request);
        else messages.sendWebhookChannel(reply, request);
    }

    private static String usage(WebhookEnum command) {
        String name = command.getKoreanName();
        String example = command.getExamples().isEmpty() ? name : command.getExamples().getFirst().invocation(name);
        return "사용법 `" + example + "` · 자세한 안내 `$도움말 " + name.substring(1) + "`";
    }

    private String search(String input, String text) {
        if (!settings.isEnabled()) return "현재 핫딜 수집이 꺼져 있습니다.";
        String alias = HotdealQuery.clean(text.split(" ", 2)[0]);
        boolean legacy = alias.equalsIgnoreCase("$hsa") || alias.equalsIgnoreCase("$hotdealSearchApi")
                || alias.equals(HotdealQuery.clean("$ㅗㄴㅁ"));
        var query = HotdealQuery.parse(input, legacy);
        var rows = store.search(query, LocalDateTime.now(Deal.SEOUL));
        if (rows.isEmpty()) return query.page() == 0
                ? "최근 7일간 조건에 맞는 핫딜이 없습니다. 수집 상태는 `$핫딜상태`로 확인해 주세요."
                : "이 페이지에 핫딜이 없습니다. 첫 페이지 번호는 0입니다.";
        int count = Math.min(rows.size(), query.size());
        String body = HotdealNotifications.results(rows.subList(0, count));
        if (body.length() > 15000) return "결과가 너무 깁니다. 페이지당 건수를 줄여 주세요. 예시 `$핫딜 0 5`";
        String next = rows.size() > count && (query.page() + 2) * query.size() <= HotdealQuery.WINDOW
                ? " · 다음 페이지 번호 " + (query.page() + 1) : "";
        return "**핫딜** · 최근 7일 · 페이지 " + query.page() + " · " + count + "건" + next + "\n\n"
                + body + "\n\n한국시간 기준 · 종료 표시 제외 · 상품명은 확인된 판매처로 연결하며, 구매 주소가 없으면 기존 글을 엽니다.";
    }

    private String status() {
        if (!settings.isEnabled()) return "현재 핫딜 수집과 자동 발송이 꺼져 있습니다.";
        var table = new MattermostTable(MattermostTable.Column.left("수집 경로"), MattermostTable.Column.left("결과"),
                MattermostTable.Column.center("마지막 시도"), MattermostTable.Column.center("마지막 성공"));
        var feeds = store.feeds();
        for (var feed : feeds) {
            String result = switch (feed.result()) {
                case "OK" -> "성공";
                case "UNCHANGED" -> "변경 없음";
                case "PARTIAL" -> "부분 수집";
                case "STALE" -> "지연 · " + Arrays.stream(feed.stale().split(","))
                        .map(HotdealCommands::label).collect(Collectors.joining(", "));
                case "DENIED", "POLICY_DENIED" -> "접근 제한";
                case "THROTTLED" -> "호출 제한";
                case "NETWORK" -> "연결 실패";
                case "INVALID_FEED" -> "응답 형식 오류";
                default -> feed.result().matches("HTTP_[0-9]{3}") ? feed.result() : "확인 필요";
            };
            if (feed.retry() != null) {
                result += " · " + TIME.format(feed.retry()) + " 이후 재시도";
            }
            table.row(label(feed.name()), result, date(feed.attempt()), date(feed.success()));
        }
        String routes = feeds.isEmpty() ? "아직 수집 기록이 없습니다." : table.render();
        var origins = store.origins(LocalDateTime.now(Deal.SEOUL));
        var breakdown = new MattermostTable(MattermostTable.Column.left("원장 API"),
                MattermostTable.Column.left("출처"), MattermostTable.Column.right("신규 저장"));
        for (var origin : origins) {
            breakdown.row(Deal.ledger(origin.provider()), Deal.origin(origin.source()), origin.added() + "건");
        }
        return "**핫딜 수집 상태** · 한국시간\n\n" + routes
                + "\n\n**최근 24시간 신규 저장**\n\n" + (origins.isEmpty() ? "신규 저장 내역이 없습니다." : breakdown.render())
                + "\n\n미완료 페이지 구간 " + store.gapCount() + "개 · 채널 자동 발송 "
                + (ready(false) ? "예약 가능 · " + HotdealDigest.INTERVAL_MINUTES + "분마다 중복 제외 전부 · 글당 최대 "
                    + HotdealDigest.MAX_ITEMS + "건씩 분할" : "꺼짐")
                + "\n채널 요약 정리 " + (settings.isRemovePostsEnabled()
                    ? settings.getRetentionHours() + "시간 후 · 보호 글 제외" : "자동 삭제 꺼짐")
                + "\n" + dmStatus();
    }

    private static String date(LocalDateTime value) {
        return value == null ? "-" : TIME.format(value);
    }

    private static String label(String feed) {
        return switch (feed) {
            case "SHEET" -> "핫딜시트";
            case "SHEET_RSS" -> "핫딜시트 RSS";
            case "SHEET_PAGE" -> "핫딜시트 후속 페이지";
            case "STATUS" -> "핫딜시트 출처 상태";
            case "DETAIL" -> "핫딜시트 상세";
            case "UJU" -> "우주딜";
            case "UJU_IMAGES" -> "우주딜 출처·이미지";
            case "UJU_RSS" -> "우주딜 RSS";
            default -> {
                var site = DealSource.fromSlug(feed);
                yield site == null ? "기타" : site.label;
            }
        };
    }

    private boolean ready(boolean dm) {
        var outbox = outboxes.getIfAvailable();
        return settings.canPublish(dm) && outbox != null;
    }

    private String dmStatus() {
        return ready(true) ? "자동 DM 예약 가능 · 신규 핫딜 중 등록 조건에 맞는 글을 5분마다 중복 없이 보냅니다."
                + "\n상품명은 띄어쓰기·한영 별칭·유사 철자도 확인합니다. 모델 번호와 용량은 구분합니다. `$도움말 핫딜알림`"
                : "자동 DM은 꺼져 있습니다. 키워드 등록만으로 알림이 발송되지는 않습니다.";
    }
}
