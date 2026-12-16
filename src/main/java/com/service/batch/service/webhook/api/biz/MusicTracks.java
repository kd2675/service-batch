package com.service.batch.service.webhook.api.biz;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.service.batch.database.crawling.entity.MusicEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.web.util.UriUtils;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;

/** Only consume fields needed for search and playback. Optional metadata may be absent. */
final class MusicTracks {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern IMAGE = Pattern.compile("/[0-9/]+[.](?:jpe?g|png|webp)", Pattern.CASE_INSENSITIVE);
    private static final Pattern VIDEO = Pattern.compile("[A-Za-z0-9_-]{11}");
    private static final String WATCH = "https://www.youtube.com/watch?v=";

    private MusicTracks() {}

    private static JsonNode body(ResponseEntity<String> response) throws JsonProcessingException {
        if (response == null || !response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
            throw new IllegalStateException("Missing provider response");
        }
        var json = JSON.readTree(response.getBody());
        if (!json.isObject()) throw new IllegalStateException("Invalid provider response");
        return json;
    }

    static List<MusicEntity> parse(ResponseEntity<String> response, int limit) throws JsonProcessingException {
        var json = body(response);
        if (json.has("ret_code") && json.path("ret_code").asInt(-1) != 0) {
            throw new IllegalStateException("Bugs search failed");
        }
        if (json.isEmpty()) return List.of();
        var tracks = json.path("list");
        if (!tracks.isArray()) throw new IllegalStateException("Missing track list");
        var unique = new LinkedHashMap<Long, MusicEntity>();
        for (var track : tracks) {
            var id = track.path("track_id");
            long no = id.asLong(0);
            String title = field(track, "track_title");
            if (no <= 0 || !Long.toString(no).equals(id.asText()) || title.isBlank() || unique.containsKey(no)) continue;
            var artists = new LinkedHashSet<String>();
            for (var artist : track.path("artists")) {
                String name = field(artist, "artist_nm");
                if (!name.isEmpty()) artists.add(name);
            }
            var album = track.path("album");
            String image = album.path("image").path("path").asText("");
            String cover = IMAGE.matcher(image).matches()
                    ? "![](https://image.bugsm.co.kr/album/images/200" + image + " =50x50)" : null;
            unique.put(no, MusicEntity.builder().slct("b").no(no).title(title)
                    .singer(shorten(String.join(", ", artists))).album(field(album, "title"))
                    .albumImg(cover).pubDate(releaseDate(album)).build());
            if (unique.size() == limit) break;
        }
        if (!tracks.isEmpty() && unique.isEmpty()) throw new IllegalStateException("No valid tracks");
        return List.copyOf(unique.values());
    }

    private static String field(JsonNode node, String name) {
        String value = node.path(name).textValue();
        return value == null ? "" : shorten(value.replaceAll("(?U)\\s+", " ").strip());
    }

    private static String shorten(String text) {
        return text.codePointCount(0, text.length()) <= 255 ? text : text.substring(0, text.offsetByCodePoints(0, 255));
    }

    private static LocalDate releaseDate(JsonNode album) {
        for (var key : List.of("release_ymd", "release_local_ymd")) {
            try {
                String date = album.path(key).asText("");
                if (!date.isBlank()) return LocalDate.parse(date, DateTimeFormatter.BASIC_ISO_DATE);
            } catch (DateTimeParseException ignored) {
                // An update timestamp is not a release date.
            }
        }
        return null;
    }

    static String query(MusicEntity track) {
        return (track.getTitle() + " " + track.getSinger()).strip();
    }

    static String searchLink(MusicEntity track) {
        return "https://www.youtube.com/results?search_query="
                + UriUtils.encode(query(track), StandardCharsets.UTF_8);
    }

    static String videoLink(ResponseEntity<String> response) throws JsonProcessingException {
        for (var video : body(response).findValues("videoRenderer")) {
            String id = video.path("videoId").asText("");
            if (VIDEO.matcher(id).matches()) return WATCH + id;
        }
        return null;
    }

    static boolean playable(String link) {
        return link != null && link.startsWith(WATCH) && VIDEO.matcher(link.substring(WATCH.length())).matches();
    }

    static String cell(String text) {
        if (text == null || text.isBlank()) return "-";
        return text.replaceAll("[\\r\\n\\t]+", " ").replace("|", "｜").replace("@", "＠")
                .replace("[", "［").replace("]", "］").replace("`", "＇").replace("*", "＊").replace("\\", "＼");
    }

    private static String cover(String image) {
        return image != null && image.matches("!\\[\\]\\(https://image[.]bugsm[.]co[.]kr/album/images/200/[0-9/]+[.](?i:jpe?g|png|webp)(?:[?]version=[0-9.]+)? =50x50\\)")
                ? image : "-";
    }

    static String render(List<MusicEntity> tracks, MusicQuery query) {
        StringBuilder out = new StringBuilder("**음악 검색** · 페이지 ").append(query.page())
                .append(" · ").append(tracks.size()).append("곡\n")
                .append("| 번호 | 표지 | 곡명 | 가수 | 앨범 발매일 | YouTube |\n|--:|:--:|:--|:--|:--:|:--:|\n");
        for (var track : tracks) {
            boolean ready = playable(track.getYoutubeLink());
            String link = ready ? "[재생](" + track.getYoutubeLink() + ")" : "[검색](" + searchLink(track) + ")";
            if (link.length() > 650) link = "`$음악재생 " + track.getId() + "`";
            out.append("| ").append(track.getId()).append(" | ")
                    .append(cover(track.getAlbumImg())).append(" | ")
                    .append(cell(track.getTitle())).append(" | ").append(cell(track.getSinger())).append(" | ")
                    .append(track.getPubDate() == null ? "-" : track.getPubDate()).append(" | ")
                    .append(link).append(" |\n");
        }
        return out.append("재생 예시 `$음악재생 ").append(tracks.getFirst().getId()).append("`").toString();
    }
}
