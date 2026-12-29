package com.service.batch.service.webhook.api.biz;

import com.service.batch.cron.writer.MattermostWriter;
import com.service.batch.database.crawling.entity.NewsEntity;
import com.service.batch.service.market.IndexReport;
import com.service.batch.service.market.flow.FlowReport;
import com.service.batch.service.lotto.biz.LottoService;
import com.service.batch.service.news.search.RecentNewsQuery;
import com.service.batch.service.market.MarketReport;
import com.service.batch.service.market.StockReport;
import com.service.batch.service.news.search.NewsTrends;
import com.service.batch.service.news.search.RecentNewsSearch;
import com.service.batch.service.webhook.api.dto.WebhookDTO;
import com.service.batch.utils.MattermostUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.batch.item.Chunk;
import org.springframework.web.client.RestClientException;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class WebhookNewsCommandsTest {
    private final MattermostUtil mattermost = mock(MattermostUtil.class);
    private final RecentNewsSearch search = mock(RecentNewsSearch.class);
    private final WebhookSVCImpl webhook = new WebhookSVCImpl(mattermost, mock(MusicSVC.class),
            search, mock(LottoService.class), mock(IndexReport.class),
            mock(MarketReport.class), mock(StockReport.class), mock(NewsTrends.class), mock(FlowReport.class), null);

    @ParameterizedTest
    @ValueSource(strings = {"$scn", "$scni 키워드", "$scnd 3", "$subscribeNews", "$subscribeNewsIns 키워드", "$subscribeNewsDel 3"})
    void formerSubscriptionCommandsReturnTheUnknownCommandResponse(String text) {
        WebhookDTO request = request(text);

        webhook.cmdCall(request);

        verify(mattermost).sendWebhookChannel("잘못된 입력입니다. 설명을 보시려면 [$c]를 입력해주세요", request);
        verifyNoInteractions(search);
    }

    @Test
    void helpListsNewsSearchWithoutTheFormerSubscriptionCommands() {
        WebhookDTO request = request("$c");
        ArgumentCaptor<String> help = ArgumentCaptor.forClass(String.class);

        webhook.cmdCall(request);

        verify(mattermost).sendWebhookChannel(help.capture(), eq(request));
        assertThat(help.getValue()).contains("`$뉴스 반도체` · 최근 기사 검색 · Luxir", "`$뉴스2 반도체` · 최근 기사 검색 · OpenSearch").doesNotContain("$subscribeNews", "$scn");
    }

    @ParameterizedTest
    @ValueSource(strings = {"$뉴스2", "$news2", "$n2", "$ㅜ2"})
    void comparisonUsesOnlyOpenSearch(String command) {
        WebhookDTO request = request(command + " AI 칩 수출 규제");
        RecentNewsQuery query = RecentNewsQuery.parse(request.getText());
        when(search.openSearch(query)).thenReturn(List.of());
        webhook.cmdCall(request);
        verify(search).openSearch(query);
        verifyNoMoreInteractions(search);
        verify(mattermost).sendWebhookChannel("**뉴스2 · OpenSearch**\n\n검색된 기사가 없습니다.", request);
    }

    @ParameterizedTest
    @ValueSource(strings = {"$뉴스", "$news", "$n", "$ㅜ"})
    void defaultUsesOnlyLuxirAndShowsModeAndSyncStatus(String command) {
        WebhookDTO request = request(command + " 삼성전자,HBM4 1 5");
        var query = RecentNewsQuery.parse(request.getText());
        when(search.luxir(query)).thenReturn(new RecentNewsSearch.LuxirPage("bm25", true, List.of()));
        webhook.cmdCall(request);
        verify(search).luxir(query);
        verifyNoMoreInteractions(search);
        var reply = ArgumentCaptor.forClass(String.class);
        verify(mattermost).sendWebhookChannel(reply.capture(), eq(request));
        assertThat(reply.getValue()).contains("Luxir", "키워드 검색", "동기화 중", "기사가 없습니다");
    }

    @Test
    void defaultKeepsTheArticleTableAndShowsTheActualEngine() {
        WebhookDTO request = request("$뉴스 반도체 수출");
        var articles = List.of(NewsEntity.builder().title("반도체 수출 증가").link("https://news.test/7")
                .pubDate(LocalDateTime.of(2026, 12, 22, 12, 0)).build());
        when(search.luxir(RecentNewsQuery.parse(request.getText())))
                .thenReturn(new RecentNewsSearch.LuxirPage("hybrid", false, articles));
        webhook.cmdCall(request);
        var reply = ArgumentCaptor.forClass(String.class);
        verify(mattermost).sendWebhookChannel(reply.capture(), eq(request));
        assertThat(reply.getValue()).contains("뉴스 · Luxir", "키워드 + 의미 검색",
                "[반도체 수출 증가](https://news.test/7)").doesNotContain("동기화 중");
    }

    @Test
    void defaultNeverSubstitutesOpenSearchResultsOnFailure() {
        WebhookDTO request = request("$뉴스 반도체");
        var query = RecentNewsQuery.parse(request.getText());
        when(search.luxir(query)).thenThrow(new RestClientException("503"));
        webhook.cmdCall(request);
        verify(search).luxir(query);
        verifyNoMoreInteractions(search);
        var reply = ArgumentCaptor.forClass(String.class);
        verify(mattermost).sendWebhookChannel(reply.capture(), eq(request));
        assertThat(reply.getValue()).contains("Luxir", "$뉴스2 검색어");
    }

    @Test
    void comparisonUsageKeepsItsOwnName() {
        WebhookDTO request = request("$뉴스2");
        webhook.cmdCall(request);
        verifyNoInteractions(search);
        var reply = ArgumentCaptor.forClass(String.class);
        verify(mattermost).sendWebhookChannel(reply.capture(), eq(request));
        assertThat(reply.getValue()).contains("$뉴스2 검색어", "페이지");
    }

    @Test
    void webhookAndScheduledNewsKeepOneRowPerArticleAndIdenticalLinks() {
        WebhookDTO request = request("$뉴스2 경제");
        var date = LocalDateTime.of(2026, 12, 16, 9, 0);
        var articles = List.of(
                NewsEntity.builder().title("첫 기사\n속보 | @all").link("https://news.test/a|b").pubDate(date).build(),
                NewsEntity.builder().title("다음 기사").link("https://news.test/c").pubDate(date).build());
        when(search.openSearch(RecentNewsQuery.parse(request.getText()))).thenReturn(articles);

        webhook.cmdCall(request);

        var reply = ArgumentCaptor.forClass(String.class);
        verify(mattermost).sendWebhookChannel(reply.capture(), eq(request));
        var batch = new MattermostWriter(null, null, null).convertNewsMattermostMessage(new Chunk<>(articles));
        assertThat(reply.getValue()).isEqualTo("**뉴스2 · OpenSearch**\n\n" + batch);
        assertThat(batch.lines().toList()).hasSize(4).endsWith(
                "| 2026-12-16 09:00:00 | [첫 기사 속보 ｜ ＠all](https://news.test/a%7Cb) |",
                "| 2026-12-16 09:00:00 | [다음 기사](https://news.test/c) |");
    }

    @Test
    void reportsAnUnavailableSearchApiInTheChannel() {
        WebhookDTO request = request("$n2 담양 기본소득");
        RecentNewsQuery query = RecentNewsQuery.parse(request.getText());
        when(search.openSearch(query)).thenThrow(new RestClientException("503"));

        webhook.cmdCall(request);

        verify(search).openSearch(query);
        verifyNoMoreInteractions(search);
        var reply = ArgumentCaptor.forClass(String.class);
        verify(mattermost).sendWebhookChannel(reply.capture(), eq(request));
        assertThat(reply.getValue()).contains("OpenSearch", "$뉴스 검색어");
    }

    @Test
    void reportsThePageLimitWithoutCallingSearch() {
        WebhookDTO request = request("$n 금리 20 5");
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);

        webhook.cmdCall(request);

        verifyNoInteractions(search);
        verify(mattermost).sendWebhookChannel(message.capture(), eq(request));
        assertThat(message.getValue()).contains("$뉴스 검색어", "상위 100건");
    }

    private static WebhookDTO request(String text) {
        WebhookDTO request = new WebhookDTO();
        request.setText(text);
        return request;
    }
}
