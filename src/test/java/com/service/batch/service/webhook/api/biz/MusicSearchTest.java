package com.service.batch.service.webhook.api.biz;

import com.service.batch.database.crawling.entity.MusicEntity;
import com.service.batch.database.crawling.repository.MusicREP;
import com.service.batch.service.webhook.api.dto.WebhookDTO;
import com.service.batch.utils.BugsApiUtil;
import com.service.batch.utils.BugsApiUtilImpl;
import com.service.batch.utils.MattermostUnconfirmedException;
import com.service.batch.utils.MattermostUtil;
import com.service.batch.utils.YoutubeApiUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class MusicSearchTest {
    private final MattermostUtil messages = mock(MattermostUtil.class);
    private final MusicREP repo = mock(MusicREP.class);
    private final BugsApiUtil bugs = mock(BugsApiUtil.class);
    private final YoutubeApiUtil youtube = mock(YoutubeApiUtil.class);
    private final MusicSVCImpl service = new MusicSVCImpl(null, messages, bugs, youtube, repo);

    private static WebhookDTO request(String text) {
        var request = new WebhookDTO();
        request.setText(text);
        return request;
    }

    @Test
    void parsesMobileSpacingPunctuationAndNumericTitles() {
        assertThat(MusicQuery.parse("$음악검색 아이유　 밤편지")).isEqualTo(new MusicQuery("아이유 밤편지", 0, 5));
        assertThat(MusicQuery.parse("$ms Don't Stop Me Now ２ １０")).isEqualTo(new MusicQuery("Don't Stop Me Now", 2, 10));
        assertThat(MusicQuery.parse("$ms “Summer 1 2”")).isEqualTo(new MusicQuery("Summer 1 2", 0, 5));
        assertThat(MusicQuery.parse("$ms 2002")).isEqualTo(new MusicQuery("2002", 0, 5));
    }

    @ParameterizedTest
    @ValueSource(strings = {"$ms 가수 곡명 0 11", "$ms 가수 곡명 -2 5", "$ms '제목' 1", "$ms ‘ ’", "$ms 제목 9999999999999 1"})
    void invalidQueriesNeverCallProvider(String input) {
        var request = request(input);
        service.musicSearch(request);
        verifyNoInteractions(bugs, youtube, repo);
        verify(messages).sendWebhookChannel(contains("사용법"), same(request));
    }

    @Test
    void preservesLiteralPlusAndOtherQueryCharacters() {
        var client = mock(RestTemplate.class);
        new BugsApiUtilImpl(client).conn("track", "A+B & #1", 2, 5);
        var uri = ArgumentCaptor.forClass(URI.class);
        verify(client).getForEntity(uri.capture(), eq(String.class));
        assertThat(uri.getValue().getRawQuery()).isEqualTo("type=track&query=A%2BB%20%26%20%231&page=2&size=5");
    }

    @Test
    void mergesOnceByTrackIdPreservesOrderAndHandlesMissingMetadataWithoutVideoCalls() {
        var request = request("$음악검색 아이유 밤편지");
        var cached = MusicEntity.builder().id(123L).slct("b").no(10L).title("곡").singer("가수")
                .youtubeLink("https://www.youtube.com/watch?v=abcdef12345").build();
        when(bugs.conn("track", "아이유 밤편지", 1, 5)).thenReturn(ResponseEntity.ok("""
                {"ret_code":0,"list":[null,{"track_id":0},{"track_id":20,"track_title":"표|지 @all","upd_dt":1698267671000},
                  {"track_id":20,"track_title":"중복"},{"track_id":10,"track_title":"곡",
                   "artists":[{"artist_nm":"가수"},{"artist_nm":"게스트"},null],
                   "album":{"image":{"path":"/20/200.jpg"},"release_ymd":"20170324"}}]}
                """));
        when(repo.findBySlctAndNoInOrderByIdAsc("b", List.of(20L, 10L))).thenReturn(List.of(cached));
        when(repo.saveAll(anyList())).thenAnswer(call -> {
            List<MusicEntity> rows = call.getArgument(0);
            assertThat(rows).extracting(MusicEntity::getNo).containsExactly(20L, 10L);
            assertThat(rows.getFirst().getPubDate()).isNull();
            ReflectionTestUtils.setField(rows.getFirst(), "id", 124L);
            return rows;
        });
        service.musicSearch(request);
        var reply = ArgumentCaptor.forClass(String.class);
        verify(messages).sendWebhookChannel(reply.capture(), same(request));
        assertThat(reply.getValue()).containsSubsequence("2곡", "| 124 |", "표｜지 ＠all", "[검색]", "| 123 |",
                        "200/20/200.jpg", "가수, 게스트", "2017-03-24", "[재생]", "$음악재생 124")
                .doesNotContain("null", "중복", "@all", "2023-");
        verifyNoInteractions(youtube);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 5, 10})
    void keepsTheMattermostTableSeparateFromTheHeadingAndPlaybackHint(int count) {
        var tracks = LongStream.rangeClosed(1, count)
                .mapToObj(id -> MusicEntity.builder().id(id).title("곡|명\n라이브").singer("가수\r\nA")
                        .albumImg("![](https://image.bugsm.co.kr/album/images/200/20/200.jpg =50x50)").build())
                .toList();
        String message = MusicTracks.render(tracks, new MusicQuery("곡", 0, count));

        String[] blocks = message.split("\n\n", -1);
        assertThat(blocks).hasSize(3);
        assertThat(blocks[0]).isEqualTo("**음악 검색** · 페이지 0 · " + count + "곡");
        var lines = blocks[1].lines().toList();
        assertThat(lines).hasSize(count + 2)
                .startsWith("| 번호 | 표지 | 곡명 | 가수 | 앨범 발매일 | YouTube |", "|---:|:---:|:---|:---|:---:|:---:|");
        for (String row : lines.subList(2, lines.size())) {
            assertThat(row).startsWith("| ").endsWith(" |").contains("곡｜명 라이브", "가수 A", "=50x50)", "[검색](");
            assertThat(row.chars().filter(c -> c == '|').count()).isEqualTo(7);
        }
        assertThat(blocks[2]).isEqualTo("재생 예시 `$음악재생 1`");
    }

    @Test
    void keepsThePlaybackCommandInTheLastCellWhenTheSearchUrlIsTooLong() {
        var track = MusicEntity.builder().id(42L).title("노래".repeat(80)).singer("가수")
                .albumImg("![](https://example.org/other.jpg =50x50)").build();
        String message = MusicTracks.render(List.of(track), new MusicQuery("노래", 0, 5));
        assertThat(message).contains("| 42 | - |", "| 가수 | - | `$음악재생 42` |\n\n재생 예시")
                .doesNotContain("example.org", "search_query=");
    }

    @ParameterizedTest
    @ValueSource(strings = {"<html>", "{\"ret_code\":401,\"list\":[]}", "{\"list\":null}", "{\"list\":[{}]}"})
    void distinguishesProviderFailuresFromEmptySearchAndSyntaxErrors(String json) {
        var request = request("$ms 검색어");
        when(bugs.conn("track", "검색어", 1, 5)).thenReturn(ResponseEntity.ok(json));
        service.musicSearch(request);
        verify(messages).sendWebhookChannel(contains("잠시 후"), same(request));
        verifyNoInteractions(repo, youtube);
    }

    @Test
    void usesOnlyPlayableVideoResultsAndCachesOnDemand() {
        var request = request("$mp 20");
        var track = MusicEntity.builder().id(20L).title("곡명").singer("가수").build();
        when(repo.findTop1ByIdOrderByIdDesc(20L)).thenReturn(Optional.of(track));
        when(youtube.conn("곡명 가수")).thenReturn(ResponseEntity.ok("""
                {"videoId":"wrongId1234","contents":[{"videoRenderer":{"videoId":"invalid"}},
                {"videoRenderer": {"videoId": "abcdef12345"}}]}
                """));
        service.musicPlay(request);
        String link = "https://www.youtube.com/watch?v=abcdef12345";
        verify(repo).updateYoutubeLink(20L, link);
        verify(messages).sendWebhookChannel(link, request);
        track.updYoutubeLink(link);
        service.musicPlay(request);
        verify(youtube, times(1)).conn(anyString());
    }

    @Test
    void leavesMissingVideoUncachedAndOffersManualSearch() {
        var request = request("$mp 1");
        when(repo.findTop1ByIdOrderByIdDesc(1L)).thenReturn(Optional.of(
                MusicEntity.builder().id(1L).title("A+B").singer("C").build()));
        when(youtube.conn("A+B C")).thenReturn(ResponseEntity.ok("{\"videoId\":\"bad\"}"));
        service.musicPlay(request);
        verify(messages).sendWebhookChannel(contains("search_query=A%2BB%20C"), same(request));
        verify(repo, never()).updateYoutubeLink(anyLong(), anyString());
    }

    @Test
    void neverTurnsAnUnconfirmedDeliveryIntoASecondReply() {
        var request = request("$ms 곡");
        when(bugs.conn("track", "곡", 1, 5)).thenReturn(ResponseEntity.ok("{\"list\":[]}"));
        doThrow(new MattermostUnconfirmedException()).when(messages).sendWebhookChannel(anyString(), same(request));
        assertThatThrownBy(() -> service.musicSearch(request)).isInstanceOf(MattermostUnconfirmedException.class);
        verify(messages).sendWebhookChannel("검색된 음악이 없습니다.", request);
        verifyNoMoreInteractions(messages);
    }
}
