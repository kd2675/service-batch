package com.service.batch.service.webhook.api.biz;

import com.service.batch.hotdeal.HotdealCommands;
import com.service.batch.service.market.IndexReport;
import com.service.batch.service.market.flow.FlowReport;
import com.service.batch.service.market.MarketIndex;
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
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

class WebhookCommandsTest {
    private final MattermostUtil mattermost = mock(MattermostUtil.class);
    private final MusicSVC music = mock(MusicSVC.class);
    private final RecentNewsSearch search = mock(RecentNewsSearch.class);
    private final LottoService lotto = mock(LottoService.class);
    private final IndexReport indices = mock(IndexReport.class);
    private final MarketReport market = mock(MarketReport.class);
    private final StockReport stock = mock(StockReport.class);
    private final FlowReport flow = mock(FlowReport.class);
    private final NewsTrends trends = mock(NewsTrends.class);
    private final HotdealCommands hotdeals = mock(HotdealCommands.class);
    private final WebhookSVCImpl webhook = new WebhookSVCImpl(mattermost, music, search, lotto, indices, market, stock, trends, flow, hotdeals);

    @Test
    void hotdealHelpConnectsSearchAndMyNotificationsWithoutExecutingEither() {
        assertThat(helpReply("$도움말 핫딜")).contains("`$핫딜 뽐뿌,SSD 0 10`", "`$hs`", "`$hsa`",
                "`$핫딜상태`", "`$핫딜알림 그래픽카드`", "`$핫딜목록`", "`$핫딜해제 12`", "참여자에게 보입니다");
        assertThat(helpReply("$도움말 핫딜알림")).contains("아이페드", "영문 5자", "로지텍", "Logitech",
                "`$핫딜알림 SSD,1TB`", "11TB는 제외", "채널에 보입니다");
    }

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

    @ParameterizedTest
    @ValueSource(strings = {"코스닥", "거래대금", "전체"})
    void routesMoverOptionsAndListsThemInHelp(String option) {
        org.mockito.Mockito.when(market.movers(option)).thenReturn(option + " 결과");
        assertReply("$급등 " + option, option + " 결과");
        assertReply("$u " + option, option + " 결과");
        assertThat(WebhookHelp.render("급등")).contains("`$급등 " + option + "`", "100억원", "±10%");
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
            "$f,$ㄹ,$환율", "$s,$ㄴ,$주식", "$j,$ㅓ,$주식", "$i,$ㅑ,$이슈", "$r,$ㄱ,$급상승",
            "$d,$ㅇ,$주사위", "$g,$ㅎ,$금", "$u,$ㅕ,$급등", "$v,$ㅍ,$VIX", "$vk,$ㅍㅏ,$VKOSPI",
            "$fg,$ㄹㅎ,$미국공포탐욕지수", "$kfg,$ㅏㄹㅎ,$한국공포탐욕지수",
            "$t,$ㅅ,$퇴근", "$ut,$ㅕㅅ,$출근", "$n,$ㅜ,$뉴스", "$k,$ㅏ,$코스피", "$e,$ㄷ,$나스닥",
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
    @CsvSource({"$개미,210,''", "$외국인,211,''", "$기관,212,''", "$연기금,213,''", "$사모펀드,214,''",
            "$수급 삼성전자,215,삼성전자", "$개미지표,216,''", "$개미지표 120,216,120", "$개미지표 강도,216,강도",
            "$매집,217,''", "$손절,218,''", "$이상수급,219,''"})
    void routesInvestorQueriesByWholeCommand(String text, int id, String args) {
        var command = WebhookEnum.valueOf("COMMAND_" + id);
        org.mockito.Mockito.when(flow.render(command, args, "bob")).thenReturn("수급 결과");
        assertReply(text, "수급 결과");
        verify(flow).render(command, args, "bob");
        verifyNoInteractions(market, stock, search, indices);
    }

    @Test
    void flowOptionsBelongToDetailedHelp() {
        assertThat(helpReply("$도움말")).containsSubsequence("**기본 수급 조회**", "`$개미`", "`$수급 삼성전자`",
                "**수급 분석**", "`$개미지표`", "`$이상수급`").doesNotContain("$개미지표 강도", "$개미지표 120");
        assertThat(helpReply("$도움말 개미지표")).contains("`$개미지표 120`", "`$개미지표 강도`").doesNotContain("**별칭**");
    }

    @ParameterizedTest
    @CsvSource({"$j,삼성전자", "$ㅓ,SK 하이닉스", "$J,NVDA", "$ㅓ,005930"})
    void stockShortcutsForwardNamesAndCodes(String command, String query) {
        org.mockito.Mockito.when(stock.render(query)).thenReturn("종목 시세");
        assertReply(command + " " + query, "종목 시세");
        verify(stock).render(query);
    }

    @ParameterizedTest
    @CsvSource({"$kospi,''", "$k,5", "$코스피,30", "$ㅏ,5"})
    void routesKospiCommands(String command, String period) {
        WebhookDTO request = request(command + " " + period);
        org.mockito.Mockito.when(indices.render(MarketIndex.KOSPI, period)).thenReturn("시황");

        webhook.cmdCall(request);

        verify(mattermost).sendWebhookChannel("시황", request);
    }

    @ParameterizedTest
    @CsvSource({"$나스닥,''", "$nasdaq 30,30", "$e 5,5", "$ㄷ ３０,30", "$E, ''"})
    void routesNasdaqCommands(String command, String period) {
        org.mockito.Mockito.when(indices.render(MarketIndex.NASDAQ, period)).thenReturn("나스닥 시황");
        assertReply(command, "나스닥 시황");
        verifyNoInteractions(market, stock, search);
    }

    @ParameterizedTest
    @CsvSource({
            "$미국공포탐욕지수,US_SENTIMENT,''", "$공포지수,US_SENTIMENT,''", "$공포 5,US_SENTIMENT,5",
            "$공포탐욕지수 미국 30,US_SENTIMENT,30", "$fg 30,US_SENTIMENT,30", "$공포 탐욕지수 5,US_SENTIMENT,5",
            "$한국공포탐욕지수 5,KR_SENTIMENT,5", "$공포지수 코스피,KR_SENTIMENT,''", "$공포 한국 ３０,KR_SENTIMENT,30",
            "$공포탐욕지수 국내 5,KR_SENTIMENT,5", "$코스피공포지수 30,KR_SENTIMENT,30", "$kfg,KR_SENTIMENT,''",
            "$미국공포탐욕지수 한국,US_SENTIMENT,한국", "$한국공포탐욕지수 미국,KR_SENTIMENT,미국",
            "$VIX 30,VIX,30", "$v 5,VIX,5", "＄ㅍ ３０,VIX,30", "$vix,VIX,''",
            "$VKOSPI 30,VKOSPI,30", "$vk 5,VKOSPI,5", "$ㅍㅏ,VKOSPI,''", "$공포지수 vkospi,VKOSPI,''"})
    void routesSentimentAndVolatilitySeparately(String command, MarketIndex index, String period) {
        org.mockito.Mockito.when(indices.render(index, period)).thenReturn(index.name());
        assertReply(command, index.name());
        verifyNoMoreInteractions(mattermost);
        verify(indices).render(index, period);
        verifyNoMoreInteractions(indices);
        verifyNoInteractions(market, stock, search, flow);
    }

    @Test
    void helpDistinguishesScoresFromOptionVolatility() {
        assertThat(helpReply("$도움말 공포지수")).contains("**$미국공포탐욕지수**", "CNN", "0~100점", "$미국공포탐욕지수 30")
                .doesNotContain("VIX");
        assertThat(helpReply("$도움말 한국공포탐욕지수")).contains("Appnaly", "장중 추정", "$한국공포탐욕지수 5")
                .doesNotContain("VKOSPI");
        assertThat(helpReply("$도움말 vix")).contains("S&P 500", "$VIX 30", "`$v`", "`$ㅍ`");
        assertThat(helpReply("$도움말 vkospi")).contains("코스피 200", "$VKOSPI 30", "`$vk`", "`$ㅍㅏ`");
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
    @ValueSource(strings = {"  \t  ", "$핫딜알림전부삭제", "$hotdealSearchApi2",
            "$playlist", "$pl", "$playlistAdd 1", "$pad 1", "$playlistRemove 1", "$prm 1",
            "$watch", "$w", "$watchList", "$wl", "$watchAdd '영화' 10", "$wad '영화' 10",
            "$watchY 2", "$wy 2", "$watchRemove 2", "$wrm 2"})
    void handlesEmptyInputAndRemovedCommandsAsUnknown(String text) {
        WebhookDTO request = request(text);

        webhook.cmdCall(request);

        verify(mattermost).sendWebhookChannel("잘못된 입력입니다. 설명을 보시려면 [$c]를 입력해주세요", request);
        verifyNoInteractions(music, search, lotto, hotdeals);
    }

    @ParameterizedTest
    @EnumSource(value = WebhookEnum.class, names = {"COMMAND_600", "COMMAND_602", "COMMAND_603", "COMMAND_604", "COMMAND_605"})
    void allHotdealAliasesRouteOnceWithTheSameRequester(WebhookEnum command) {
        for (String alias : command.names().toList()) {
            var request = request(alias + "\tSSD,뽐뿌 0 5");
            request.setUserId("requester");
            webhook.cmdCall(request);
            verify(hotdeals).execute(command, "SSD,뽐뿌 0 5", request);
            assertThat(request.getUserId()).isEqualTo("requester");
        }
        verifyNoMoreInteractions(hotdeals);
        verifyNoInteractions(mattermost, music, search);
    }

    @ParameterizedTest
    @ValueSource(strings = {"$c", "$ㅊ", "$도움말", "$command", "$도움말 전체"})
    void overviewShowsOneKoreanInvocationPerCommandGroupedByTopic(String input) {
        String help = helpReply(input);
        assertThat(help).containsSubsequence(
                        "`$도움말`", "`$도움말 음악검색`",
                        "**출퇴근**", "`$퇴근`", "`$출근`",
                        "**뉴스**", "`$뉴스 반도체`", "`$이슈`", "`$급상승`",
                        "**주식**", "`$코스피`", "`$나스닥`", "`$미국공포탐욕지수`", "`$한국공포탐욕지수`", "`$VIX`", "`$VKOSPI`", "`$주식 삼성전자`", "`$급등`",
                        "**환율·귀금속**", "`$환율`", "`$금`",
                        "**핫딜**", "`$핫딜`", "`$핫딜상태`", "`$핫딜알림 그래픽카드`", "`$핫딜목록`", "`$핫딜해제 12`",
                        "**음악**", "`$음악`", "`$음악검색 아이유 밤편지`", "`$음악재생 561`",
                        "**게임·로또**", "`$가위바위보 4`", "`$주사위`", "`$로또`")
                .doesNotContain("$kospi", "$ㅡㄴ", "$ㄱ네", "$코스피 30", "$hotdeal", "$playlist", "$watch");
        var names = help.lines().filter(line -> line.startsWith("- `"))
                .map(line -> line.split("`")[1].split(" ")[0]).toList();
        assertThat(names).containsExactlyInAnyOrderElementsOf(Arrays.stream(WebhookEnum.values())
                .filter(command -> command != WebhookEnum.COMMAND).map(WebhookEnum::getKoreanName).toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"$도움말 음악검색", "$c $ms", "$command MUSICSEARCH", "$ㅊ ㅡㄴ", "＄도움말　＄ＭＳ"})
    void detailAcceptsNamesAndAliasesWithOrWithoutPrefix(String input) {
        assertThat(helpReply(input)).containsSubsequence("**$음악검색**", "**사용 예시**",
                        "`$음악검색 아이유 밤편지`", "`$음악검색 '아이유 밤편지' 0 10`",
                        "**별칭**", "`$musicSearch`", "`$ms`", "`$ㅡㄴ`")
                .doesNotContain("$음악재생", "$로또");
    }

    @ParameterizedTest
    @EnumSource(WebhookEnum.class)
    void detailShowsEveryRegisteredAliasAndExampleWithoutRunningTheCommand(WebhookEnum command) {
        String name = command.getKoreanName();
        String detail = helpReply("$도움말 " + name);
        assertThat(detail).startsWith("**" + name + "**").contains(command.getValue());
        command.names().filter(alias -> !alias.equals(name)).forEach(alias -> {
            assertThat(detail).contains("`" + alias + "`");
            assertThat(WebhookHelp.render(alias)).isEqualTo(detail);
        });
        for (var example : command.getExamples()) {
            assertThat(detail).contains("`" + example.invocation(name) + "`", example.description());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"$도움말 @all", "$도움말 로또 123"})
    void unknownDetailPointsToOverviewWithoutRepeatingInput(String input) {
        assertThat(helpReply(input)).contains("명령어를 찾지 못했습니다", "`$도움말`").doesNotContain("@all", "123");
    }

    private String helpReply(String input) {
        WebhookDTO request = request(input);
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        webhook.cmdCall(request);
        verify(mattermost).sendWebhookChannel(message.capture(), eq(request));
        verifyNoMoreInteractions(mattermost);
        verifyNoInteractions(music, search, lotto, indices, market, stock, trends, flow, hotdeals);
        return message.getValue();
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
        request.setWebhookType("bob");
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
