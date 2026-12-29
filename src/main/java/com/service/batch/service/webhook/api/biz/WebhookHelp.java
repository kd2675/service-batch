package com.service.batch.service.webhook.api.biz;

import com.service.batch.service.webhook.api.vo.WebhookEnum;
import com.service.batch.service.webhook.api.vo.WebhookEnum.Category;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.stream.Collectors;

final class WebhookHelp {
    private WebhookHelp() {}

    static String render(String argument) {
        String target = Normalizer.normalize(argument, Normalizer.Form.NFKC).strip();
        if (target.isEmpty() || target.equals("전체")) return overview();
        return WebhookEnum.find(target.startsWith("$") ? target : "$" + target)
                .map(WebhookHelp::detail)
                .orElse("명령어를 찾지 못했습니다. `$도움말`에서 목록을 확인해 주세요.");
    }

    private static String overview() {
        var out = new StringBuilder("**명령어 목록** · `$도움말`\n예시와 별칭 보기 → `$도움말 음악검색`");
        for (Category category : Category.values()) {
            if (category == Category.HELP) continue;
            String items = Arrays.stream(WebhookEnum.values())
                    .filter(command -> command.getCategory() == category)
                    .map(WebhookHelp::summary)
                    .collect(Collectors.joining("\n"));
            if (!items.isEmpty()) out.append("\n\n**").append(category.getTitle()).append("**\n").append(items);
        }
        return out.toString();
    }

    private static String summary(WebhookEnum command) {
        String name = command.getKoreanName();
        var examples = command.getExamples();
        return line(examples.isEmpty() ? name : examples.getFirst().invocation(name), command.getValue());
    }

    private static String detail(WebhookEnum command) {
        String name = command.getKoreanName();
        var out = new StringBuilder("**").append(name).append("** · ").append(command.getValue());
        if (!command.getExamples().isEmpty()) {
            out.append("\n\n**사용 예시**");
            for (var example : command.getExamples()) {
                out.append("\n").append(line(example.invocation(name), example.description()));
            }
        }
        String aliases = command.names().filter(alias -> !alias.equals(name))
                .map(alias -> "`" + alias + "`").collect(Collectors.joining(" · "));
        if (!aliases.isEmpty()) out.append("\n\n**별칭** ").append(aliases);
        if (command == WebhookEnum.COMMAND_600) {
            out.append("\n\n**수집 상태와 내 알림**");
            Arrays.stream(WebhookEnum.values())
                    .filter(other -> other.getCategory() == Category.HOTDEALS && other != command)
                    .forEach(other -> out.append("\n").append(summary(other)));
            out.append("\n\n채널에 입력한 키워드는 참여자에게 보입니다. 자동 알림 설정은 `$핫딜상태`에서 확인하세요.");
        }
        return out.toString();
    }

    private static String line(String input, String description) {
        return "- `" + input + "` · " + description;
    }
}
