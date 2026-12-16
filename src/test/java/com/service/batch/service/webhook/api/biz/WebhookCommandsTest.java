package com.service.batch.service.webhook.api.biz;

import com.service.batch.service.kospi.KospiReport;
import com.service.batch.service.lotto.biz.LottoService;
import com.service.batch.service.news.search.RecentNewsSearch;
import com.service.batch.service.webhook.api.dto.WebhookDTO;
import com.service.batch.service.webhook.api.vo.WebhookEnum;
import com.service.batch.utils.MattermostUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class WebhookCommandsTest {
    private final MattermostUtil mattermost = mock(MattermostUtil.class);
    private final MusicSVC music = mock(MusicSVC.class);
    private final RecentNewsSearch search = mock(RecentNewsSearch.class);
    private final LottoService lotto = mock(LottoService.class);
    private final KospiReport kospi = mock(KospiReport.class);
    private final WebhookSVCImpl webhook = new WebhookSVCImpl(mattermost, music, search, lotto, kospi);

    @ParameterizedTest
    @CsvSource({
            "$t,$ㅅ,$퇴근", "$ut,$ㅕㅅ,$출근", "$n,$ㅜ,$뉴스", "$k,$ㅏ,$코스피",
            "$m,$ㅡ,$음악", "$ms,$ㅡㄴ,$음악검색", "$mp,$ㅡㅔ,$음악재생",
            "$rsp,$ㄱ네,$가위바위보", "$lotto,$ㅣㅐㅅ새,$로또", "$c,$ㅊ,$도움말"
    })
    void koreanKeysAndNamesResolveToTheSameCommand(String english, String keys, String name) {
        WebhookEnum command = WebhookEnum.find(english).orElseThrow();
        assertThat(WebhookEnum.find(keys)).contains(command);
        assertThat(WebhookEnum.find(name)).contains(command);
        assertThat(command.commandNames()).contains(keys, name);
    }

    @ParameterizedTest
    @CsvSource({"$kospi,''", "$k,5", "$코스피,30", "$ㅏ,5"})
    void routesKospiCommands(String command, String period) {
        WebhookDTO request = request(command + " " + period);
        org.mockito.Mockito.when(kospi.render(period)).thenReturn("시황");

        webhook.cmdCall(request);

        verify(mattermost).sendWebhookChannel("시황", request);
    }

    @ParameterizedTest
    @CsvSource({"$ㄱ네 3, 3", "$ㄱㄴㅔ 2, 2", "$rsp 1, 1", "$rsp 4, 4", "$rockScissorsPaper 7, 7", "$rsp 100, 100"})
    void assignsOneValidMoveToEachNumberInOrder(String text, int participants) {
        WebhookDTO request = request(text);
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);

        webhook.cmdCall(request);

        verify(mattermost).sendWebhookChannel(message.capture(), eq(request));
        var lines = message.getValue().lines().toList();
        assertThat(lines).hasSize(participants + 1);
        assertThat(lines.getFirst()).isEqualTo("가위바위보 결과 (" + participants + "명)");
        for (int number = 1; number <= participants; number++) {
            assertThat(lines.get(number)).matches(number + "번 (가위|바위|보)");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"$rsp", "$rsp 0", "$rsp -2", "$rsp 101", "$rsp 3명", "$rsp 3 4"})
    void rejectsInvalidParticipantCounts(String text) {
        WebhookDTO request = request(text);

        webhook.cmdCall(request);

        verify(mattermost).sendWebhookChannel("사용법 `$rsp 인원수` (1~100명), 예시 `$rsp 4`", request);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"  \t  ", "$hs", "$hsa", "$hi", "$hd", "$hl", "$hotdealSearch", "$hotdealSearchApi",
            "$hotdealAlimIns", "$hotdealAlimDel", "$hotdealAlimList",
            "$playlist", "$pl", "$playlistAdd 1", "$pad 1", "$playlistRemove 1", "$prm 1",
            "$watch", "$w", "$watchList", "$wl", "$watchAdd '영화' 10", "$wad '영화' 10",
            "$watchY 2", "$wy 2", "$watchRemove 2", "$wrm 2"})
    void handlesEmptyInputAndRemovedCommandsAsUnknown(String text) {
        WebhookDTO request = request(text);

        webhook.cmdCall(request);

        verify(mattermost).sendWebhookChannel("잘못된 입력입니다. 설명을 보시려면 [$c]를 입력해주세요", request);
        verifyNoInteractions(music, search, lotto);
    }

    @ParameterizedTest
    @ValueSource(strings = {"$c", "$ㅊ", "$도움말"})
    void helpShowsTheGameAndOmitsRemovedCommands(String command) {
        WebhookDTO request = request(command);
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);

        webhook.cmdCall(request);

        verify(mattermost).sendWebhookChannel(message.capture(), eq(request));
        assertThat(message.getValue()).contains("$rockScissorsPaper, $rsp", "$rsp 4", "$news, $n", "$kospi, $k, $ㅏ, $코스피", "$ㅡㄴ", "$ㄱ네", "$로또")
                .doesNotContain("$hotdeal", "$hs", "$hi", "$hd", "$hl", "$playlist", "$watch");
    }

    @Test
    void retainsMusicAndLotteryHandlers() {
        WebhookDTO random = request("$m");
        WebhookDTO query = request("$ms '노래' 0 10");
        WebhookDTO song = request("$mp\t561");
        WebhookDTO winning = request("$lotto");

        webhook.cmdCall(random);
        webhook.cmdCall(query);
        webhook.cmdCall(song);
        webhook.cmdCall(winning);

        assertThat(song.getText()).isEqualTo("$mp 561");
        verify(music).music(random);
        verify(music).musicSearch(query);
        verify(music).musicPlay(song);
        verify(lotto).checkBob(winning);
    }

    private static WebhookDTO request(String text) {
        WebhookDTO request = new WebhookDTO();
        request.setText(text);
        return request;
    }
}
