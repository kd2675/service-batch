package com.service.batch.service.webhook.api.biz;

import com.service.batch.service.news.search.RecentNewsQuery;
import com.service.batch.service.news.search.RecentNewsSearch;
import com.service.batch.service.webhook.api.dto.WebhookDTO;
import com.service.batch.utils.MattermostUtil;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class NewsWebhookAliasTest {
    @Mock
    private MattermostUtil mattermost;
    @Mock
    private RecentNewsSearch search;
    @InjectMocks
    private WebhookSVCImpl webhook;

    @ParameterizedTest
    @ValueSource(strings = {"$news", "$n", "$ㅜ"})
    void acceptsAllNewsCommandsWithoutChangingTheSearchText(String command) {
        WebhookDTO request = new WebhookDTO();
        request.setText(command + " 담양 기본소득");
        RecentNewsQuery query = new RecentNewsQuery("담양 기본소득", List.of(), 0, 5);
        when(search.search(query)).thenReturn(List.of());

        webhook.cmdCall(request);

        verify(search).search(query);
        verify(mattermost).sendWebhookChannel("검색된 기사가 없습니다.", request);
    }
}
