package com.service.batch.service.webhook.api.biz;

import com.service.batch.database.crawling.repository.MusicREP;
import com.service.batch.service.webhook.api.dto.WebhookDTO;
import com.service.batch.utils.BugsApiUtil;
import com.service.batch.utils.MattermostUtil;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.ResponseEntity;

import static org.mockito.Mockito.*;

class MusicInputTest {
    private final MattermostUtil replies = mock(MattermostUtil.class);
    private final MusicREP music = mock(MusicREP.class);
    private final BugsApiUtil bugs = mock(BugsApiUtil.class);
    private final MusicSVCImpl service = new MusicSVCImpl(null, replies, bugs, null, music);

    @ParameterizedTest
    @ValueSource(strings = {"$음악재생", "$mp 0", "$mp -1", "$mp abc", "$mp 1 2", "$mp 9223372036854775808"})
    void rejectsInvalidTrackIds(String text) {
        var request = new WebhookDTO();
        request.setText(text);
        service.musicPlay(request);
        verify(replies).sendWebhookChannel(contains("사용법"), eq(request));
        verifyNoInteractions(music);
    }

    @ParameterizedTest
    @ValueSource(strings = {"$ms 노래 2 5", "$음악검색 '노래'  2  5", "$ms \"노래\" 2 5"})
    void honorsPagingWithOrWithoutQuotes(String text) {
        var request = new WebhookDTO();
        request.setText(text);
        when(bugs.conn("track", "노래", 3, 5)).thenReturn(ResponseEntity.ok("{}"));
        service.musicSearch(request);
        verify(bugs).conn("track", "노래", 3, 5);
        verify(replies).sendWebhookChannel("검색된 음악이 없습니다.", request);
    }

    @ParameterizedTest
    @ValueSource(strings = {"$ms", "$ms ''", "$ms '노래", "$ms 노래 -1 2", "$ms 노래 1 0", "$ms 노래 2147483647 1"})
    void rejectsInvalidSearchBeforeCallingProvider(String text) {
        var request = new WebhookDTO();
        request.setText(text);
        service.musicSearch(request);
        verifyNoInteractions(bugs);
        verify(replies).sendWebhookChannel(contains("사용법"), eq(request));
    }
}
