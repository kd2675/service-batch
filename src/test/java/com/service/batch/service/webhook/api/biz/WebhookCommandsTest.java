package com.service.batch.service.webhook.api.biz;

import com.service.batch.service.kospi.KospiReport;
import com.service.batch.service.lotto.biz.LottoService;
import com.service.batch.service.market.MarketReport;
import com.service.batch.service.market.StockReport;
import com.service.batch.service.news.search.NewsTrends;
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
    private final MarketReport market = mock(MarketReport.class);
    private final StockReport stock = mock(StockReport.class);
    private final NewsTrends trends = mock(NewsTrends.class);
    private final WebhookSVCImpl webhook = new WebhookSVCImpl(mattermost, music, search, lotto, kospi, market, stock, trends);

    @Test
    void everyHelpAliasRoutesUnambiguously() {
        for (WebhookEnum command : WebhookEnum.values()) {
            for (String key : command.commandNames().split(", ")) {
                assertThat(WebhookEnum.find(key)).as(key).contains(command);
            }
        }
    }

    @Test
    void routesSevenNewCommandsAndKeepsArguments() {
        org.mockito.Mockito.when(market.exchange()).thenReturn("환율표");
        org.mockito.Mockito.when(market.gold()).thenReturn("금시세");
        org.mockito.Mockito.when(market.movers()).thenReturn("등락률");
        org.mockito.Mockito.when(stock.render("SK 하이닉스")).thenReturn("주가");
        org.mockito.Mockito.when(trends.issues()).thenReturn("오늘 이슈");
        org.mockito.Mockito.when(trends.rising()).thenReturn("증가 키워드");
        assertReply("$환율", "환율표");
        assertReply("$ㄴ SK 하이닉스", "주가");
        assertReply("$i", "오늘 이슈");
        assertReply("$급상승", "증가 키워드");
        assertReply("$gold", "금시세");
        assertReply("$ㅕ", "등락률");
        org.mockito.Mockito.when(market.movers("나스닥")).thenReturn("나스닥 순위");
        assertReply("$급등 나스닥", "나스닥 순위");
        WebhookDTO dice = request("$ㅇ 2");
        webhook.cmdCall(dice);
        verify(mattermost).sendWebhookChannel(org.mockito.ArgumentMatchers.contains("주사위 2개"), eq(dice));
    }

    private void assertReply(String input, String expected) {
        WebhookDTO request = request(input);
        webhook.cmdCall(request);
        verify(mattermost).sendWebhookChannel(expected, request);
    }

    @ParameterizedTest
    @ValueSource(strings = {"$금", "$이슈", "$급상승"})
    void rejectsExtraArguments(String command) {
        WebhookDTO request = request(command + " 123");
        webhook.cmdCall(request);
        verify(mattermost).sendWebhookChannel(org.mockito.ArgumentMatchers.contains("사용법"), eq(request));
        verifyNoInteractions(market, trends);
    }

    @ParameterizedTest
    @CsvSource({
            "$f,$ㄹ,$환율", "$s,$ㄴ,$주식", "$i,$ㅑ,$이슈", "$r,$ㄱ,$급상승",
            "$d,$ㅇ,$주사위", "$g,$ㅎ,$금", "$u,$ㅕ,$급등",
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
    void helpGroupsCommandsByTopicAndSeparatesExamples(String command) {
        WebhookDTO request = request(command);
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);

        webhook.cmdCall(request);

        verify(mattermost).sendWebhookChannel(message.capture(), eq(request));
        String help = message.getValue();
        assertThat(help).containsSubsequence(
                        "**출퇴근**", "$t,", "$ut,",
                        "**뉴스**", "$news,", "$issue,", "$rising,",
                        "**주식**", "$kospi,", "$stock,", "$movers,",
                        "**환율·귀금속**", "$exchange,", "$gold,",
                        "**음악**", "$music,", "$musicSearch,", "$musicPlay,",
                        "**게임·로또**", "$rockScissorsPaper,", "$dice,", "$lottoSearch,",
                        "**도움말**", "$command,")
                .contains("$kospi, $k, $ㅏ, $코스피", "$ㅡㄴ", "$ㄱ네", "$로또", "\n  예시 `$rsp 4`")
                .doesNotContain("$hotdeal", "$hs", "$hi", "$hd", "$hl", "$playlist", "$watch");
        for (WebhookEnum entry : WebhookEnum.values()) {
            assertThat(help).containsOnlyOnce("- `" + entry.commandNames() + "`");
        }
    }

    @Test
    void rejectsLottoArgumentsBeforeStartingTheBrowser() {
        var request = request("$로또 1234");
        webhook.cmdCall(request);
        verify(mattermost).sendWebhookChannel(org.mockito.ArgumentMatchers.contains("사용법"), eq(request));
        verifyNoInteractions(lotto);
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

    @Test
    void handlesMobileSpacesAndKeepsKoreanKeyboardAliases() {
        org.mockito.Mockito.when(stock.render("삼성전자")).thenReturn("가격");
        assertReply("$S\u00a0삼성전자", "가격");
        assertReply("＄ㄴ　삼성전자", "가격");
        var dice = request("$D ０３개");
        webhook.cmdCall(dice);
        verify(mattermost).sendWebhookChannel(org.mockito.ArgumentMatchers.contains("주사위 3개"), eq(dice));
    }

    @Test
    void handlesDecomposedKoreanAndFullWidthMarketArguments() {
        org.mockito.Mockito.when(market.movers("NASDAQ")).thenReturn("순위");
        org.mockito.Mockito.when(stock.render("삼성전자")).thenReturn("시세");
        org.mockito.Mockito.when(market.convert("10만원 달러")).thenReturn("환산");
        assertReply(java.text.Normalizer.normalize("$주식 삼성전자", java.text.Normalizer.Form.NFD), "시세");
        assertReply("$ᄂ 삼성전자", "시세");
        assertReply("＄급등 ＮＡＳＤＡＱ", "순위");
        assertReply("$환율 10만원\t달러", "환산");
    }
}
