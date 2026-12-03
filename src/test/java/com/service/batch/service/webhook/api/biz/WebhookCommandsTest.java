package com.service.batch.service.webhook.api.biz;

import com.service.batch.service.lotto.biz.LottoService;
import com.service.batch.service.news.search.RecentNewsSearch;
import com.service.batch.service.webhook.api.dto.WebhookDTO;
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
    private final WatchSVC watch = mock(WatchSVC.class);
    private final RecentNewsSearch search = mock(RecentNewsSearch.class);
    private final LottoService lotto = mock(LottoService.class);
    private final WebhookSVCImpl webhook = new WebhookSVCImpl(mattermost, music, watch, search, lotto);

    @ParameterizedTest
    @CsvSource({"$rsp 1, 1", "$rsp 4, 4", "$rockScissorsPaper 7, 7", "$rsp 100, 100"})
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
            "$hotdealAlimIns", "$hotdealAlimDel", "$hotdealAlimList"})
    void handlesEmptyInputAndFormerHotdealCommandsAsUnknown(String text) {
        WebhookDTO request = request(text);

        webhook.cmdCall(request);

        verify(mattermost).sendWebhookChannel("잘못된 입력입니다. 설명을 보시려면 [$c]를 입력해주세요", request);
        verifyNoInteractions(music, watch, search, lotto);
    }

    @Test
    void helpShowsTheGameAndOmitsFormerHotdealCommands() {
        WebhookDTO request = request("$c");
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);

        webhook.cmdCall(request);

        verify(mattermost).sendWebhookChannel(message.capture(), eq(request));
        assertThat(message.getValue()).contains("$rockScissorsPaper, $rsp", "$rsp 4", "$news, $n")
                .doesNotContain("$hotdeal", "$hs", "$hi", "$hd", "$hl");
    }

    @Test
    void retainsMusicWatchAndLotteryHandlers() {
        WebhookDTO song = request("$mp\t561");
        WebhookDTO watchRequest = request("$watchAdd '영화' 80");
        WebhookDTO winning = request("$lotto");

        webhook.cmdCall(song);
        webhook.cmdCall(watchRequest);
        webhook.cmdCall(winning);

        assertThat(song.getText()).isEqualTo("$mp 561");
        verify(music).musicPlay(song);
        verify(watch).watchAdd(watchRequest);
        verify(lotto).checkBob(winning);
    }

    private static WebhookDTO request(String text) {
        WebhookDTO request = new WebhookDTO();
        request.setText(text);
        return request;
    }
}
