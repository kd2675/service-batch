package com.service.batch.service.webhook.api.vo;

import lombok.Getter;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

@Getter
public enum WebhookEnum {
    COMMAND_100(100L, "$t", "$ㅅ", "퇴근까지 남은 시간 알려드립니다."),
    COMMAND_101(101L, "$ut", "$ㅕㅅ", "출근 후 지난 시간 알려드립니다."),

    COMMAND_200(200L, "$news", "$n", "최근 뉴스 검색 ($ㅜ). 예시 $n 미국이 중국에 AI 칩을 못 팔게 하는 조치 / $n 삼성전자,HBM4 0 5", "$ㅜ"),

    COMMAND_300(300L, "$music", "$m", "전체 리스트 에서 랜덤으로 노래 추천."),
    COMMAND_301(301L, "$musicSearch", "$ms", "노래검색 ex)$musicSearch '노래' 0(pageNo) 10(pagePerCnt<=10)"),
    COMMAND_302(302L, "$musicPlay", "$mp", "뮤직 임베디드 ex)$musicPlay 561(musicSearch 번호)"),
    COMMAND_303(303L, "$playlist", "$pl", "플레이리스트"),
    COMMAND_304(304L, "$playlistAdd", "$pad", "플레이리스트 노래 추가 ex)playlistAdd 321(musicSearch 번호)"),
    COMMAND_305(305L, "$playlistRemove", "$prm", "플레이리스트 노래 삭제 ex)playlistRemove 2(playlist id)"),

    COMMAND_400(400L, "$watch", "$w", "추천 리스트 에서 랜덤으로 영화&미드&애니 추천."),
    COMMAND_401(401L, "$watchList", "$wl", "추천 영화&미드&애니 리스트 ex)$watchList"),
    COMMAND_402(402L, "$watchAdd", "$wad", "추천 영화&미드&애니 리스트 추가 ex)$watchAdd '제목' 10(평점)"),
    COMMAND_403(403L, "$watchY", "$wy", "추천 영화&미드&애니 리스트 봣음 ex)$watchY 2(watchList id)"),
    COMMAND_404(404L, "$watchRemove", "$wrm", "추천 영화&미드&애니 리스트 삭제 ex)$watchRemove 2(watchList id)"),

    COMMAND_500(500L, "$rockScissorsPaper", "$rsp", "번호 순서대로 가위·바위·보 무작위 배정. 예시 $rsp 4 (1~100명)"),

    COMMAND_800(800L, "$lottoSearch", "$lotto", "로또 당첨 확인"),
    COMMAND(9999L, "$command", "$c", "명령어 설명");

    private final Long id;
    private final String key;
    private final String shortKey;
    private final String value;
    private final List<String> aliases;

    WebhookEnum(Long id, String key, String shortKey, String value, String... aliases) {
        this.id = id;
        this.key = key;
        this.shortKey = shortKey;
        this.value = value;
        this.aliases = List.of(aliases);
    }

    public static Optional<WebhookEnum> find(String command) {
        return Arrays.stream(values())
                .filter(value -> value.key.equals(command) || value.shortKey.equals(command) || value.aliases.contains(command))
                .findFirst();
    }
}
