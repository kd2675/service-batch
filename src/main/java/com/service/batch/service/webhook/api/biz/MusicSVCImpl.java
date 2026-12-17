package com.service.batch.service.webhook.api.biz;


import com.service.batch.database.crawling.entity.MusicEntity;
import com.service.batch.database.crawling.repository.MusicREP;
import com.service.batch.service.webhook.api.dto.WebhookDTO;
import com.service.batch.utils.MattermostTable;
import com.service.batch.utils.BugsApiUtil;
import com.service.batch.utils.ChromeDriverConnUtil;
import com.service.batch.utils.MattermostUtil;
import com.service.batch.utils.YoutubeApiUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.nodes.Document;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;

@Slf4j
@RequiredArgsConstructor
@Service
public class MusicSVCImpl implements MusicSVC {
    private final String URL = "https://vibe.naver.com/track/";

    private final ChromeDriverConnUtil chromeDriverConnUtil;
    private final MattermostUtil mattermostUtil;
    private final BugsApiUtil bugsApiUtil;
    private final YoutubeApiUtil youtubeApiUtil;

    private final MusicREP musicREP;

    @Override
    public void notRun(WebhookDTO webhookDTO){
        mattermostUtil.sendWebhookChannel("잘못된 입력입니다. 설명을 보시려면 [$c]를 입력해주세요", webhookDTO);
    }

    @Override
    public void musicSearch(WebhookDTO request) {
        MusicQuery query;
        try {
            query = MusicQuery.parse(request.getText());
        } catch (IllegalArgumentException e) {
            mattermostUtil.sendWebhookChannel(MusicQuery.USAGE, request);
            return;
        }
        String reply;
        try {
            var response = bugsApiUtil.conn("track", query.text(), query.page() + 1, query.size());
            var tracks = MusicTracks.parse(response, query.size());
            reply = tracks.isEmpty() ? "검색된 음악이 없습니다." : MusicTracks.render(storeTracks(tracks), query);
        } catch (RuntimeException | IOException e) {
            log.warn("Music search unavailable: {}", e.getClass().getSimpleName());
            reply = "음악 검색을 완료하지 못했습니다. 잠시 후 다시 시도해 주세요.";
        }
        mattermostUtil.sendWebhookChannel(reply, request);
    }

    // Serialize local lookups and inserts only. HTTP calls and message delivery stay outside.
    private synchronized List<MusicEntity> storeTracks(List<MusicEntity> tracks) {
        var byNumber = new HashMap<Long, MusicEntity>();
        var numbers = tracks.stream().map(MusicEntity::getNo).toList();
        for (var cached : musicREP.findBySlctAndNoInOrderByIdAsc("b", numbers)) {
            byNumber.putIfAbsent(cached.getNo(), cached);
        }
        var changed = new ArrayList<MusicEntity>();
        for (var track : tracks) {
            var cached = byNumber.get(track.getNo());
            if (cached == null) {
                changed.add(track);
            } else if (refresh(cached, track)) {
                changed.add(cached);
            }
        }
        if (!changed.isEmpty()) {
            for (var saved : musicREP.saveAll(changed)) byNumber.put(saved.getNo(), saved);
        }
        return numbers.stream().map(byNumber::get).toList();
    }

    private boolean refresh(MusicEntity cached, MusicEntity track) {
        String artist = track.getSinger().isBlank() ? cached.getSinger() : track.getSinger();
        String album = track.getAlbum().isBlank() ? cached.getAlbum() : track.getAlbum();
        String image = track.getAlbumImg() == null ? cached.getAlbumImg() : track.getAlbumImg();
        // Older Bugs rows stored the provider update timestamp as the release date.
        if (Objects.equals(cached.getTitle(), track.getTitle()) && Objects.equals(cached.getSinger(), artist)
                && Objects.equals(cached.getAlbum(), album) && Objects.equals(cached.getAlbumImg(), image)
                && Objects.equals(cached.getPubDate(), track.getPubDate())) return false;
        cached.updMusic(album, track.getTitle(), artist, cached.getLyrics(), track.getPubDate());
        cached.updAlbumImg(image);
        return true;
    }

    private String playback(MusicEntity track) {
        if (MusicTracks.playable(track.getYoutubeLink())) return track.getYoutubeLink();
        String link;
        try {
            link = MusicTracks.videoLink(youtubeApiUtil.conn(MusicTracks.query(track)));
        } catch (RuntimeException | IOException e) {
            log.warn("Video search unavailable: {}", e.getClass().getSimpleName());
            link = null;
        }
        if (link == null) return "재생 링크를 확인하지 못했습니다. [YouTube에서 검색](" + MusicTracks.searchLink(track) + ")";
        try {
            musicREP.updateYoutubeLink(track.getId(), link);
        } catch (RuntimeException failure) {
            log.warn("Could not cache video link for track {}", track.getId());
        }
        return link;
    }

    @Override
    public void musicPlay(WebhookDTO webhookDTO) {
        String[] parts = webhookDTO.getText().strip().split("\\s+", 2);
        long id;
        try {
            id = parts.length == 2 && parts[1].matches("[0-9]{1,19}") ? Long.parseLong(parts[1]) : 0;
        } catch (NumberFormatException overflow) {
            id = 0;
        }
        if (id <= 0) {
            mattermostUtil.sendWebhookChannel("사용법 `$음악재생 561` (음악 검색 결과의 번호)", webhookDTO);
            return;
        }

        String reply;
        try {
            reply = musicREP.findTop1ByIdOrderByIdDesc(id).map(this::playback).orElse("해당 음악이 없습니다.");
        } catch (RuntimeException failure) {
            log.warn("Music playback unavailable: {}", failure.getClass().getSimpleName());
            reply = "음악을 조회하지 못했습니다. 잠시 후 다시 시도해 주세요.";
        }
        mattermostUtil.sendWebhookChannel(reply, webhookDTO);
    }

    @Transactional(readOnly = true)
    @Override
    public void music(WebhookDTO webhookDTO) {
        String reply = musicREP.findMusicRand().map(track -> {
            String link = MusicTracks.playable(track.getYoutubeLink())
                    ? "[재생](" + track.getYoutubeLink() + ")" : "[검색](" + MusicTracks.searchLink(track) + ")";
            return MattermostTable.text(track.getTitle()) + " " + MattermostTable.text(track.getSinger())
                    + (track.getPubDate() == null ? "" : " " + track.getPubDate()) + " " + link;
        }).orElse("해당 음악이 없습니다.");
        mattermostUtil.sendWebhookChannel(reply, webhookDTO);
    }

    @jakarta.transaction.Transactional
    @Override
    public void insMusic() {
        Integer i = 84500000;

        for (Integer no = i; no > 84499950; no--) {
            try {
                Document doc = chromeDriverConnUtil.conn(URL + String.valueOf(no));
                String title = doc.getElementsByTag("main").get(0).getElementsByClass("title").get(0).ownText();
                String singer = doc.getElementsByTag("main").get(0).getElementsByClass("link_sub_title").get(0).getElementsByClass("text").get(0).ownText();
                String album = doc.getElementsByTag("main")
                        //                .get(0).getElementsByClass("end_section")
                        .get(0).getElementsByClass("album_info_area")
                        .get(0).getElementsByClass("text_area")
                        .get(0).getElementsByClass("title")
                        .get(0).ownText();
                String lyrics = doc.getElementsByTag("main")
                        .get(0).getElementsByClass("lyrics")
                        .get(0).children()
                        .get(0).ownText();
                String pubDate = doc.getElementsByTag("main")
                        .get(0).getElementsByClass("album_info_area")
                        .get(0).getElementsByClass("date").get(0).ownText();
                String[] split = pubDate.split("\\.");
                LocalDate localDate = LocalDate.of(Integer.parseInt(split[0]), Integer.parseInt(split[1]), Integer.parseInt(split[2]));

//                log.info("doc : {}", doc);
//
//                log.info("title : {}", title);
//                log.info("singer : {}", singer);
//                log.info("album : {}", album);
//                log.info("lyrics : {}", lyrics);
//                log.info("pubDate : {}", localDate);
                final Integer number = no;

                musicREP.findTop1ByNoOrderByIdDesc(no.longValue()).ifPresentOrElse(
                        (v)->{
                            v.updMusic(album, title, singer, lyrics, localDate);

                            musicREP.save(v);
                        },
                        ()->{
                            musicREP.save(
                                    MusicEntity.builder()
                                            .no(number.longValue())
                                            .title(title)
                                            .singer(singer)
                                            .album(album)
                                            .lyrics(lyrics)
                                            .pubDate(localDate)
                                            .build()
                            );
                        }
                );

                log.info("done : {}", no);

            } catch (Exception e) {
                log.error("{} insMusic error", no, e);

                final Integer number = no;

                musicREP.findTop1ByNoOrderByIdDesc(no.longValue()).ifPresentOrElse(
                        (v)->{},
                        ()->{
                            musicREP.save(
                                    MusicEntity.builder()
                                            .no(number.longValue())
                                            .title("")
                                            .singer("")
                                            .build()
                            );
                        }
                );
            }
        }
    }
}
