package com.service.batch.service.webhook.api.vo;

import lombok.Getter;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

@Getter
public enum WebhookEnum {
    COMMAND_100(100L, Category.WORK, "$t", "$ㅅ", List.of(), "$퇴근", "18시까지 남은 시간"),
    COMMAND_101(101L, Category.WORK, "$ut", "$ㅕㅅ", List.of(), "$출근", "오전 8시 30분부터 지난 시간"),

    COMMAND_200(200L, Category.NEWS, "$news", "$n", List.of("$ㅜ"), "$뉴스", "최근 기사 검색 · Luxir",
            example("반도체", "키워드와 의미를 함께 검색"),
            example("미국의 AI 칩 수출 규제", "문장 검색"),
            example("삼성전자,HBM4 0 5", "두 키워드를 모두 포함한 첫 5건")),
    COMMAND_223(223L, Category.NEWS, "$news2", "$n2", List.of("$ㅜ2"), "$뉴스2", "최근 기사 검색 · OpenSearch 비교용",
            example("반도체", "키워드와 의미를 함께 검색"), example("미국의 AI 칩 수출 규제", "문장 검색"),
            example("삼성전자,HBM4 0 5", "두 키워드를 모두 포함한 첫 5건")),
    COMMAND_201(201L, Category.STOCKS, "$kospi", "$k", List.of("$ㅏ"), "$코스피", "시황과 투자자별 수급",
            example("", "종합 시황"), example("5", "최근 5거래일 추세"), example("30", "최근 30거래일 추세")),
    COMMAND_208(208L, Category.STOCKS, "$nasdaq", "$e", List.of("$ㄷ"), "$나스닥", "나스닥 종합지수와 미국 시황",
            example("", "종합 시황"), example("5", "최근 5거래일 추세"), example("30", "최근 30거래일 추세")),
    COMMAND_221(221L, Category.STOCKS, "$feargreed", "$fg", List.of("$ㄹㅎ", "$공포탐욕지수", "$공포탐욕", "$공포지수", "$공포", "$미국공포지수"),
            "$미국공포탐욕지수", "미국 주식 투자 심리 · CNN 일별 기록 (0~100점)",
            example("", "심리 구간·직전 대비 변화·5회 그래프"), example("5", "최근 5회 그래프와 해설"), example("30", "최근 30회 그래프·평균·최저·최고")),
    COMMAND_222(222L, Category.STOCKS, "$koreafeargreed", "$kfg", List.of("$ㅏㄹㅎ", "$코스피공포탐욕지수", "$한국공포지수", "$코스피공포지수", "$코스피공포"),
            "$한국공포탐욕지수", "코스피 투자 심리 · Appnaly 장중 추정·종가 (0~100점)",
            example("", "심리 구간·직전 대비 변화·5회 그래프"), example("5", "최근 5회 그래프와 해설"), example("30", "최근 30회 그래프·평균·최저·최고")),
    COMMAND_209(209L, Category.STOCKS, "$VIX", "$v", List.of("$ㅍ", "$미국변동성지수"), "$VIX", "미국 S&P 500 예상 변동성",
            example("", "VIX와 직전 20거래일 평균 비교"), example("5", "최근 5거래일 추세"), example("30", "최근 30거래일 추세")),
    COMMAND_220(220L, Category.STOCKS, "$VKOSPI", "$vk", List.of("$ㅍㅏ", "$한국변동성지수"), "$VKOSPI", "국내 코스피 200 예상 변동성",
            example("", "일별 종가와 직전 20거래일 평균 비교"), example("5", "최근 5거래일 추세"), example("30", "최근 30거래일 추세")),
    COMMAND_202(202L, Category.RATES_AND_METALS, "$exchange", "$f", List.of("$ㄹ"), "$환율", "환율 조회와 금액 환산",
            example("", "달러·100엔·유로·위안 환율"),
            example("100달러", "달러를 원화로"), example("10만원 달러", "원화를 달러로"), example("1만엔", "엔화를 원화로")),
    COMMAND_203(203L, Category.STOCKS, "$stock", "$s", List.of("$ㄴ", "$j", "$ㅓ"), "$주식", "시세·5거래일 등락률·뉴스",
            example("삼성전자", "국내 종목명"), example("005930", "국내 종목 코드"), example("NVDA", "미국 종목 코드")),
    COMMAND_204(204L, Category.NEWS, "$issue", "$i", List.of("$ㅑ"), "$이슈", "최근 24시간 주요 키워드",
            example("", "기사 제목에 자주 등장한 키워드 순위")),
    COMMAND_205(205L, Category.NEWS, "$rising", "$r", List.of("$ㄱ"), "$급상승", "최근 3시간 언급 증가 순위",
            example("", "직전 3시간과 최근 3시간의 기사 제목을 비교")),
    COMMAND_206(206L, Category.RATES_AND_METALS, "$gold", "$g", List.of("$ㅎ"), "$금", "국내 금값과 국제 금·은 시세",
            example("", "국내 금 1g·한 돈과 국제 금·은 선물 시세")),
    COMMAND_207(207L, Category.STOCKS, "$movers", "$u", List.of("$ㅕ"), "$급등", "국내 급등락 거래대금 순 · 시장별 등락률",
            example("", "코스피·코스닥 ±10% 이상, 100억원 이상 · 거래대금 순 각 10종목"),
            example("거래대금", "기본 조회와 동일 · 국내 ETF·ETN·스팩 제외"),
            example("코스피", "코스피 상승·하락률 각 10종목"), example("코스닥", "코스닥 상승·하락률 각 10종목"),
            example("나스닥", "나스닥 상승·하락률 각 최대 10종목"), example("전체", "세 시장의 등락률 순위")),

    COMMAND_210(210L, Category.FLOWS, "$개미", "개인 순매수 상위"),
    COMMAND_211(211L, Category.FLOWS, "$외국인", "외국인 순매수 상위"),
    COMMAND_212(212L, Category.FLOWS, "$기관", "기관 순매수 상위"),
    COMMAND_213(213L, Category.FLOWS, "$연기금", "기금(한투) 순매수 상위"),
    COMMAND_214(214L, Category.FLOWS, "$사모펀드", "사모펀드 순매수 상위"),
    COMMAND_215(215L, Category.FLOWS, "$수급", "종목별 5거래일 수급",
            example("삼성전자", "종목명으로 조회"), example("005930", "종목코드로 조회")),
    COMMAND_216(216L, Category.FLOW_STATS, "$개미지표", "개인 순매수 이후 수익률",
            example("", "최근 60개 선정일 · 1·5·20거래일 후 성과"),
            example("120", "최근 120개 선정일 분석"), example("강도", "거래대금 대비 순매수 비율 기준")),
    COMMAND_217(217L, Category.FLOW_STATS, "$매집", "5거래일 이상 연속 순매수"),
    COMMAND_218(218L, Category.FLOW_STATS, "$손절", "하락 종목 중 개인 순매도 급증"),
    COMMAND_219(219L, Category.FLOW_STATS, "$이상수급", "평소보다 큰 순매수"),

    COMMAND_600(600L, Category.HOTDEALS, "$hotdeal", "$h",
            List.of("$ㅗ", "$핫딜검색", "$hotdealSearch", "$hs", "$ㅗㄴ", "$hotdealSearchApi", "$hsa", "$ㅗㄴㅁ"),
            "$핫딜", "최근 7일 수집분 검색 · 종료 표시 제외",
            example("", "최신 5건 · 이전 API 별칭도 수집 DB에서 조회"),
            example("아이폰 17", "상품명, 판매처, 분류 또는 출처로 검색"),
            example("핫딜시트,뽐뿌", "원장 API와 원 게시판을 함께 검색"),
            example("뽐뿌,SSD 0 10", "쉼표 조건 최대 8개 모두 일치 · 첫 페이지 0, 페이지당 1~10건"),
            example("\"아이폰 17\" 1 5", "두 번째 페이지 · 상위 100건까지 조회")),
    COMMAND_605(605L, Category.HOTDEALS, "$hotdealStatus", "$hst", List.of("$ㅗㄴㅅ"), "$핫딜상태",
            "경로별 마지막 수집과 지연·발송 설정"),
    COMMAND_602(602L, Category.HOTDEALS, "$hotdealAlimIns", "$hi", List.of("$ㅗㅑ", "$핫딜등록", "$핫딜알림등록"),
            "$핫딜알림", "내 키워드 등록 · 본인 DM으로 응답",
            example("그래픽카드", "본인 계정에 최대 10개 · 자동 발송 설정은 별도"),
            example("아이패드", "아이페드도 알림 · 한글 3자 이상은 자모 하나, 영문 5자 이상은 철자 하나까지 허용"),
            example("로지텍", "등록된 한영 별칭인 Logitech도 알림"),
            example("SSD,1TB", "두 조건 모두 일치 · 1 TB는 포함하고 11TB는 제외"),
            example("루리웹,PS5", "모든 조건이 일치하는 새 글 · 명령어 입력은 채널에 보입니다")),
    COMMAND_604(604L, Category.HOTDEALS, "$hotdealAlimList", "$hl", List.of("$ㅗㅣ", "$ㅚ", "$핫딜알림목록"),
            "$핫딜목록", "내 키워드와 등록 번호를 DM으로 확인"),
    COMMAND_603(603L, Category.HOTDEALS, "$hotdealAlimDel", "$hd", List.of("$ㅗㅇ", "$핫딜삭제", "$핫딜알림삭제", "$핫딜알림해제"),
            "$핫딜해제", "내 키워드 해제 · 본인 DM으로 응답",
            example("12", "$핫딜목록에서 확인한 등록 번호")),

    COMMAND_300(300L, Category.MUSIC, "$music", "$m", List.of("$ㅡ"), "$음악", "무작위로 한 곡 추천"),
    COMMAND_301(301L, Category.MUSIC, "$musicSearch", "$ms", List.of("$ㅡㄴ"), "$음악검색", "가수·곡명 검색",
            example("아이유 밤편지", "기본 5곡"), example("'아이유 밤편지' 0 10", "첫 페이지(0), 최대 10곡")),
    COMMAND_302(302L, Category.MUSIC, "$musicPlay", "$mp", List.of("$ㅡㅔ"), "$음악재생", "곡 번호로 재생 링크 찾기",
            example("561", "음악 검색 결과의 번호를 입력")),

    COMMAND_500(500L, Category.GAMES, "$rockScissorsPaper", "$rsp", List.of("$ㄱ네", "$ㄱㄴㅔ"), "$가위바위보",
            "참가자별 무작위 배정", example("4", "1~100명에게 무작위로 배정")),
    COMMAND_501(501L, Category.GAMES, "$dice", "$d", List.of("$ㅇ"), "$주사위", "주사위 1~10개 굴리기",
            example("", "6면 주사위 1개"), example("3", "주사위 3개와 합계")),
    COMMAND_800(800L, Category.GAMES, "$lottoSearch", "$lotto", List.of("$ㅣㅐㅅ새", "$ㅣㅐㅅㅅㅐ"), "$로또",
            "최신 회차 당첨 확인", example("", "로또 6/45 구매 내역과 게임별 당첨 결과 조회")),

    COMMAND(9999L, Category.HELP, "$command", "$c", List.of("$ㅊ"), "$도움말", "명령어 안내",
            example("", "전체 목록"), example("음악검색", "명령어별 사용 예시와 별칭"));

    public record Example(String arguments, String description) {
        public String invocation(String name) {
            return arguments.isEmpty() ? name : name + " " + arguments;
        }
    }

    private static Example example(String arguments, String description) {
        return new Example(arguments, description);
    }

    @Getter
    public enum Category {
        WORK("출퇴근"),
        NEWS("뉴스"),
        STOCKS("주식"),
        FLOWS("기본 수급 조회"),
        FLOW_STATS("수급 분석"),
        RATES_AND_METALS("환율·귀금속"),
        HOTDEALS("핫딜"),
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
    private final String koreanName;
    private final String value;
    private final List<Example> examples;
    private final List<String> normalizedNames;

    WebhookEnum(Long id, Category category, String name, String description, Example... examples) {
        this(id, category, name, name, List.of(), name, description, examples);
    }

    WebhookEnum(Long id, Category category, String key, String shortKey, List<String> keyboardAliases,
                String koreanName, String value, Example... examples) {
        this.id = id;
        this.category = category;
        this.key = key;
        this.shortKey = shortKey;
        this.koreanName = koreanName;
        this.aliases = Stream.concat(keyboardAliases.stream(), Stream.of(koreanName)).toList();
        this.value = value;
        this.examples = List.of(examples);
        this.normalizedNames = names().map(WebhookEnum::normalize).toList();
    }

    public Stream<String> names() {
        return Stream.concat(Stream.of(key, shortKey), aliases.stream()).distinct();
    }

    public String commandNames() {
        return String.join(", ", names().toList());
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
