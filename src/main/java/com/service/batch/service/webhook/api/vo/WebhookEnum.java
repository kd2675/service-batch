package com.service.batch.service.webhook.api.vo;

import lombok.Getter;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

@Getter
public enum WebhookEnum {
    COMMAND_100(100L, Category.WORK, "$t", "$ㅅ", List.of("$퇴근"), "퇴근까지 남은 시간 (18시 기준)"),
    COMMAND_101(101L, Category.WORK, "$ut", "$ㅕㅅ", List.of("$출근"), "출근 후 지난 시간 (8시 30분 기준)"),

    COMMAND_200(200L, Category.NEWS, "$news", "$n", List.of("$ㅜ", "$뉴스"),
            "키워드나 문장으로 최근 뉴스 검색", "$n 미국이 중국에 AI 칩을 못 팔게 하는 조치", "$n 삼성전자,HBM4 0 5"),
    COMMAND_201(201L, Category.STOCKS, "$kospi", "$k", List.of("$ㅏ", "$코스피"),
            "코스피 시황과 최근 5·30거래일 추세", "$k 5", "$k 30"),
    COMMAND_202(202L, Category.RATES_AND_METALS, "$exchange", "$f", List.of("$ㄹ", "$환율"),
            "원화 환율 조회와 금액 환산 (달러·100엔·유로·위안)", "$환율 100달러", "$환율 10만원 달러", "$환율 1만엔"),
    COMMAND_203(203L, Category.STOCKS, "$stock", "$s", List.of("$ㄴ", "$주식"),
            "국내·미국 주식 시세, 5거래일 등락률과 관련 뉴스", "$주식 삼성전자", "$s NVDA"),
    COMMAND_204(204L, Category.NEWS, "$issue", "$i", List.of("$ㅑ", "$이슈"), "최근 24시간 기사 제목에 자주 등장한 키워드"),
    COMMAND_205(205L, Category.NEWS, "$rising", "$r", List.of("$ㄱ", "$급상승"),
            "직전 3시간 대비 최근 3시간에 기사 제목 등장 건수가 늘어난 키워드"),
    COMMAND_206(206L, Category.RATES_AND_METALS, "$gold", "$g", List.of("$ㅎ", "$금"),
            "국내 금 1g·한 돈과 국제 금·은 선물 시세"),
    COMMAND_207(207L, Category.STOCKS, "$movers", "$u", List.of("$ㅕ", "$급등"),
            "코스피·나스닥 상승률과 하락률 상위 각 5종목", "$급등 나스닥"),

    COMMAND_300(300L, Category.MUSIC, "$music", "$m", List.of("$ㅡ", "$음악"), "전체 목록에서 무작위로 한 곡 추천"),
    COMMAND_301(301L, Category.MUSIC, "$musicSearch", "$ms", List.of("$ㅡㄴ", "$음악검색"),
            "곡명·가수 검색 (페이지는 0부터, 기본 5곡, 최대 10곡)", "$음악검색 아이유 밤편지", "$음악검색 '노래 제목' 0 10"),
    COMMAND_302(302L, Category.MUSIC, "$musicPlay", "$mp", List.of("$ㅡㅔ", "$음악재생"),
            "검색 결과의 곡 번호로 재생", "$음악재생 561"),

    COMMAND_500(500L, Category.GAMES, "$rockScissorsPaper", "$rsp", List.of("$ㄱ네", "$ㄱㄴㅔ", "$가위바위보"),
            "번호별로 가위·바위·보 무작위 배정 (1~100명)", "$rsp 4"),
    COMMAND_501(501L, Category.GAMES, "$dice", "$d", List.of("$ㅇ", "$주사위"),
            "6면 주사위 1~10개 굴리기", "$주사위 3"),
    COMMAND_800(800L, Category.GAMES, "$lottoSearch", "$lotto", List.of("$ㅣㅐㅅ새", "$ㅣㅐㅅㅅㅐ", "$로또"), "최신 로또 6/45 회차의 구매 내역과 게임별 당첨 결과 확인"),

    COMMAND(9999L, Category.HELP, "$command", "$c", List.of("$ㅊ", "$도움말"), "전체 명령어와 사용 예시 보기");

    @Getter
    public enum Category {
        WORK("출퇴근"),
        NEWS("뉴스"),
        STOCKS("주식"),
        RATES_AND_METALS("환율·귀금속"),
        MUSIC("음악"),
        GAMES("게임·로또"),
        HELP("도움말");

        private final String title;

        Category(String title) {
            this.title = title;
        }
    }

    private final Long id;
    private final Category category;
    private final String key;
    private final String shortKey;
    private final List<String> aliases;
    private final String value;
    private final List<String> examples;
    private final List<String> normalizedNames;

    WebhookEnum(Long id, Category category, String key, String shortKey, List<String> aliases,
                String value, String... examples) {
        this.id = id;
        this.category = category;
        this.key = key;
        this.shortKey = shortKey;
        this.aliases = aliases;
        this.value = value;
        this.examples = List.of(examples);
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
