package com.service.batch.service.webhook.api.vo;

import lombok.Getter;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

@Getter
public enum WebhookEnum {
    COMMAND_100(100L, "$t", "$ㅅ", "퇴근까지 남은 시간 알려드립니다.", "$퇴근"),
    COMMAND_101(101L, "$ut", "$ㅕㅅ", "출근 후 지난 시간 알려드립니다.", "$출근"),

    COMMAND_200(200L, "$news", "$n", "최근 뉴스 검색. 예시 $n 미국이 중국에 AI 칩을 못 팔게 하는 조치 / $n 삼성전자,HBM4 0 5", "$ㅜ", "$뉴스"),

    COMMAND_201(201L, "$kospi", "$k", "코스피 시황. 최근 5·30거래일 추세는 $k 5 / $k 30", "$ㅏ", "$코스피"),

    COMMAND_202(202L, "$exchange", "$f", "원화 환율 및 환산 (달러·100엔·유로·위안). 예시 $환율 100달러 / $환율 10만원 달러 / $환율 1만엔", "$ㄹ", "$환율"),
    COMMAND_203(203L, "$stock", "$s", "국내·미국 주식 시세, 5거래일 등락률 및 뉴스. 예시 $주식 삼성전자 / $s NVDA", "$ㄴ", "$주식"),
    COMMAND_204(204L, "$issue", "$i", "최근 24시간 주요 뉴스 이슈", "$ㅑ", "$이슈"),
    COMMAND_205(205L, "$rising", "$r", "직전 3시간 대비 최근 3시간 언급이 늘어난 뉴스 키워드", "$ㄱ", "$급상승"),
    COMMAND_206(206L, "$gold", "$g", "국내 금 1g·한 돈 및 국제 금·은 선물 시세", "$ㅎ", "$금"),
    COMMAND_207(207L, "$movers", "$u", "코스피·나스닥 상승 및 하락 상위 각 5개. 예시 $급등 나스닥", "$ㅕ", "$급등"),

    COMMAND_300(300L, "$music", "$m", "전체 리스트 에서 랜덤으로 노래 추천.", "$ㅡ", "$음악"),
    COMMAND_301(301L, "$musicSearch", "$ms", "노래검색 ex)$musicSearch '노래' 0(pageNo) 10(pagePerCnt<=10)", "$ㅡㄴ", "$음악검색"),
    COMMAND_302(302L, "$musicPlay", "$mp", "뮤직 임베디드 ex)$musicPlay 561(musicSearch 번호)", "$ㅡㅔ", "$음악재생"),

    COMMAND_500(500L, "$rockScissorsPaper", "$rsp", "번호 순서대로 가위·바위·보 무작위 배정. 예시 $rsp 4 (1~100명)", "$ㄱ네", "$ㄱㄴㅔ", "$가위바위보"),

    COMMAND_501(501L, "$dice", "$d", "6면 주사위 1~10개. 예시 $주사위 3", "$ㅇ", "$주사위"),

    COMMAND_800(800L, "$lottoSearch", "$lotto", "로또 당첨 확인", "$ㅣㅐㅅ새", "$ㅣㅐㅅㅅㅐ", "$로또"),
    COMMAND(9999L, "$command", "$c", "명령어 설명", "$ㅊ", "$도움말");

    private final Long id;
    private final String key;
    private final String shortKey;
    private final String value;
    private final List<String> aliases;
    private final List<String> normalizedNames;

    WebhookEnum(Long id, String key, String shortKey, String value, String... aliases) {
        this.id = id;
        this.key = key;
        this.shortKey = shortKey;
        this.value = value;
        this.aliases = List.of(aliases);
        this.normalizedNames = Stream.concat(Stream.of(key, shortKey), this.aliases.stream())
                .map(WebhookEnum::normalize).toList();
    }

    public String commandNames() {
        return String.join(", ", key, shortKey) + (aliases.isEmpty() ? "" : ", " + String.join(", ", aliases));
    }

    public static Optional<WebhookEnum> find(String command) {
        if (command == null) return Optional.empty();
        String normalized = normalize(command);
        return Arrays.stream(values())
                .filter(value -> value.normalizedNames.stream().anyMatch(normalized::equalsIgnoreCase))
                .findFirst();
    }

    private static String normalize(String command) {
        return Normalizer.normalize(command, Normalizer.Form.NFKC);
    }
}
