package com.service.batch.service.webhook.api.biz;

import com.service.batch.service.kospi.KospiReport;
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
import org.springframework.web.client.RestClientException;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class WebhookNewsCommandsTest {
    private final MattermostUtil mattermost = mock(MattermostUtil.class);
    private final RecentNewsSearch search = mock(RecentNewsSearch.class);
    private final WebhookSVCImpl webhook = new WebhookSVCImpl(mattermost, mock(MusicSVC.class),
            search, mock(LottoService.class), mock(KospiReport.class),
            mock(MarketReport.class), mock(StockReport.class), mock(NewsTrends.class));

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
        assertThat(help.getValue()).contains("$news, $n").doesNotContain("$subscribeNews", "$scn");
    }

    @ParameterizedTest
    @ValueSource(strings = {"$news", "$n"})
    void newsSearchStillAcceptsBothCommandNames(String command) {
        WebhookDTO request = request(command + " AI 칩 수출 규제");
        RecentNewsQuery query = RecentNewsQuery.parse(request.getText());
        when(search.search(query)).thenReturn(List.of());

        webhook.cmdCall(request);

        verify(search).search(query);
        verify(mattermost).sendWebhookChannel("검색된 기사가 없습니다.", request);
    }

    @Test
    void reportsAnUnavailableSearchApiInTheChannel() {
        WebhookDTO request = request("$n 담양 기본소득");
        RecentNewsQuery query = RecentNewsQuery.parse(request.getText());
        when(search.search(query)).thenThrow(new RestClientException("503"));

        webhook.cmdCall(request);

        verify(mattermost).sendWebhookChannel("뉴스 검색에 일시적으로 문제가 있습니다. 잠시 후 다시 시도해 주세요.", request);
    }

    @Test
    void reportsThePageLimitWithoutCallingSearch() {
        WebhookDTO request = request("$n 금리 20 5");
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);

        webhook.cmdCall(request);

        verifyNoInteractions(search);
        verify(mattermost).sendWebhookChannel(message.capture(), eq(request));
        assertThat(message.getValue()).contains("상위 100건");
    }

    private static WebhookDTO request(String text) {
        WebhookDTO request = new WebhookDTO();
        request.setText(text);
        return request;
    }
}
