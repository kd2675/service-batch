package com.service.batch.service.webhook.api.biz;


import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.service.batch.database.crawling.entity.MusicEntity;
import com.service.batch.database.crawling.repository.MusicREP;
import com.service.batch.service.webhook.api.dto.WebhookDTO;
import com.service.batch.utils.BugsApiUtil;
import com.service.batch.utils.ChromeDriverConnUtil;
import com.service.batch.utils.MattermostUtil;
import com.service.batch.utils.MattermostUnconfirmedException;
import com.service.batch.utils.YoutubeApiUtil;
import com.service.batch.utils.vo.BugsApiListVO;
import com.service.batch.utils.vo.BugsApiVO;
import io.micrometer.common.util.StringUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.nodes.Document;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.stream.Collectors;
import java.util.regex.Pattern;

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

    private static final Pattern SEARCH = Pattern.compile(
            "\\S+\\s+(?:(['\"])(.+?)\\1|([^'\"\\s]\\S*))(?:\\s+([0-9]{1,10})\\s+([0-9]{1,10}))?");

    @Transactional
    @Override
    public void musicSearch(WebhookDTO webhookDTO) {
        var match = SEARCH.matcher(webhookDTO.getText().strip());
        if (!match.matches() || (match.group(2) != null && match.group(2).isBlank())) {
            mattermostUtil.sendWebhookChannel("사용법 `$음악검색 '노래 제목' 0 5`", webhookDTO);
            return;
        }
        String searchText = match.group(2) == null ? match.group(3) : match.group(2).strip();
        long page = match.group(4) == null ? 0 : Long.parseLong(match.group(4));
        long size = match.group(5) == null ? 5 : Long.parseLong(match.group(5));
        if (page >= Integer.MAX_VALUE || size == 0) {
            mattermostUtil.sendWebhookChannel("사용법 `$음악검색 '노래 제목' 0 5` (페이지 0부터, 최대 10건)", webhookDTO);
            return;
        }
        try {
            ResponseEntity<String> conn = bugsApiUtil.conn("track", searchText, (int) page + 1, (int) Math.min(size, 10));
            BugsApiVO bugsApiVO = parseResponse(conn.getBody());

            List<MusicEntity> musicList = bugsApiVO.getList().stream()
                    .map(this::processTrack)
                    .collect(Collectors.toList());

            if (!musicList.isEmpty()) {
                mattermostUtil.sendWebhookChannel(this.mattermostConvertMsg(musicList), webhookDTO);
            } else {
                mattermostUtil.sendWebhookChannel("검색된 음악이 없습니다.", webhookDTO);
            }
        } catch (MattermostUnconfirmedException e) {
            throw e;
        } catch (Exception e) {
            this.notRun(webhookDTO);
            log.error("Error in musicSearch", e);
        }
    }

    private BugsApiVO parseResponse(String body) throws JsonProcessingException {
        ObjectMapper objectMapper = new ObjectMapper();
        objectMapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        return objectMapper.readValue(body, BugsApiVO.class);
    }

    private MusicEntity processTrack(BugsApiListVO track) {
        return musicREP.findBySlctAndNo("b", track.getTrackId())
                .map(entity -> updateExistingTrack(entity, track))
                .orElseGet(() -> createNewTrack(track));
    }

    private MusicEntity updateExistingTrack(MusicEntity entity, BugsApiListVO track) {
        if (StringUtils.isEmpty(entity.getYoutubeLink())) {
            entity.updYoutubeLink(getYoutubeLink(track.getTrackTitle(), track.getArtists().get(0).getArtistNm()));
        }
        if (StringUtils.isEmpty(entity.getAlbumImg())) {
            entity.updAlbumImg(getAlbumImageUrl(String.valueOf(track.getAlbum().getImage().get("path"))));
        }
        return musicREP.save(entity);
    }

    private MusicEntity createNewTrack(BugsApiListVO track) {
        return musicREP.save(MusicEntity.builder()
                .slct("b")
                .no(track.getTrackId())
                .title(track.getTrackTitle())
                .singer(track.getArtists().get(0).getArtistNm())
                .album(track.getAlbum().getTitle())
                .albumImg(getAlbumImageUrl(String.valueOf(track.getAlbum().getImage().get("path"))))
                .pubDate(track.getUpdDt().toInstant().atZone(ZoneId.systemDefault()).toLocalDate())
                .youtubeLink(getYoutubeLink(track.getTrackTitle(), track.getArtists().get(0).getArtistNm()))
                .build());
    }

    private String getYoutubeLink(String title, String artist) {
        ResponseEntity<String> youtubeConn = youtubeApiUtil.conn(title + " " + artist);
        String youtubeBody = youtubeConn.getBody();
        String subStr = youtubeBody.substring(youtubeBody.indexOf("\"videoId\":\"") + "\"videoId\":\"".length());
        String id = subStr.substring(0, subStr.indexOf("\""));
        return "https://www.youtube.com/watch?v=" + id;
    }

    private String getAlbumImageUrl(String imagePath) {
        return "![](https://image.bugsm.co.kr/album/images/200" + imagePath + "?version=20240419015238.0 =50x50)";
    }

    private String mattermostConvertMsg(List<MusicEntity> musicEntity) {
        StringBuilder sb = new StringBuilder();
        String header = "| id | albumImg | title | singer | pubDate | youtube |\n";
        String line = "| :-:|:-:|:-:|:--:|:-:|:--: |\n";
        sb.append(header)
                .append(line);

        musicEntity.forEach(v -> {
            String albumImg = v.getAlbumImg();
            Long no = v.getId();
            String title = v.getTitle();
            String singer = v.getSinger();
            LocalDate pubDate = v.getPubDate();
            String youtubeLink = v.getYoutubeLink() != null ? "[Link]" + "(" + v.getYoutubeLink() + ")" : "-";

            sb.append("|");
            sb.append(no);
            sb.append("|");
            sb.append(albumImg);
            sb.append("|");
            sb.append(title);
            sb.append("|");
            sb.append(singer);
            sb.append("|");
            sb.append(pubDate);
            sb.append("|");
            sb.append(youtubeLink);
            sb.append("|");
            sb.append("\n");
        });

        return sb.toString();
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

        musicREP.findTop1ByIdOrderByIdDesc(id).ifPresentOrElse(
                (musicEntity) -> {
                    String youtubeLink = musicEntity.getYoutubeLink();

                    mattermostUtil.sendWebhookChannel(youtubeLink == null || youtubeLink.isBlank()
                            ? "재생 링크가 없습니다." : youtubeLink, webhookDTO);
                },
                () -> mattermostUtil.sendWebhookChannel("해당 음악이 없습니다.", webhookDTO)
        );
    }

    @Transactional(readOnly = true)
    @Override
    public void music(WebhookDTO webhookDTO) {
        musicREP.findMusicRand().ifPresentOrElse(
                (musicEntity) -> {
                    String title = musicEntity.getTitle();
                    String singer = musicEntity.getSinger();
                    String pubDate = musicEntity.getPubDate().format(DateTimeFormatter.ofPattern("yyyy-MM-dd"));
                    String youtubeLink = musicEntity.getYoutubeLink() != null ? "[Link]" + "(" + musicEntity.getYoutubeLink() + ")" : "-";

                    String str = title + " " + singer + " " + pubDate + " " + youtubeLink;
                    mattermostUtil.sendWebhookChannel(str, webhookDTO);
                },
                () -> mattermostUtil.sendWebhookChannel("해당 음악이 없습니다.", webhookDTO)
        );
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
