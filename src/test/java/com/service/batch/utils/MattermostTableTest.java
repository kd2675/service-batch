package com.service.batch.utils;

import com.service.batch.database.crawling.dto.HotdealDTO;
import com.service.batch.database.crawling.entity.HotdealEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static com.service.batch.utils.MattermostTable.Column.center;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class MattermostTableTest {
    @Test
    void rejectsMismatchedRowsWithoutChangingTheTable() {
        var table = new MattermostTable(center("열1"), center("열2"));
        assertThatIllegalArgumentException().isThrownBy(() -> table.row("하나"));
        assertThatIllegalArgumentException().isThrownBy(() -> table.row("하나", "둘", "셋"));
        table.row("하나", "둘");
        assertThat(table.render()).isEqualTo("| 열1 | 열2 |\n|:---:|:---:|\n| 하나 | 둘 |");
    }

    @Test
    void separatesPlainTextFromLinksAndPreservesExistingUrlEscapes() {
        var table = new MattermostTable(center("값"), center("링크"));
        table.row("[외부](주소) @all\n| 다음", MattermostTable.link("제목\r\n| 부제", "https://example.org/a(1)?q=a|b%20c&n=1"));
        assertThat(table.render()).endsWith("| ［외부］(주소) ＠all ｜ 다음 | [제목 ｜ 부제](https://example.org/a%281%29?q=a%7Cb%20c&n=1) |");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "null", "/relative", "https://", "https://example.org/x\nnext", "file:///tmp/img.jpg"})
    void invalidDestinationsLeaveTextAndAnImagePlaceholder(String target) {
        var table = new MattermostTable(center("제목"), center("이미지"));
        table.row(MattermostTable.link("상품명", target), MattermostTable.image(target, 50));
        assertThat(table.render()).endsWith("| 상품명 | - |");
    }

    @Test
    void channelAndKeywordDealsKeepAllFiveColumnsEvenWithMissingImages() {
        String title = "행사\r\n상품|한정 @channel";
        String price = "1만원 | 무료\n배송";
        String url = "https://example.org/p?q=1|2";
        var item = HotdealEntity.builder().title(title).link(url).priceStr(price).shop("브랜드|몰").img("").build();
        var dto = new HotdealDTO(1L, 1L, title, price, url, null, "매장", "사이트", "n");
        dto.setCreatedAt("2026-12-16T10:00:00");

        var channel = MattermostFeeds.hotdeals(List.of(item, item)).lines().toList();
        var alert = MattermostFeeds.hotdealAlerts(List.of(dto), "인기|추천\n상품").lines().toList();

        String common = " | - | [행사 상품｜한정 ＠channel](https://example.org/p?q=1%7C2) | 1만원 ｜ 무료 배송 | ";
        assertThat(channel).hasSize(4);
        assertThat(channel.subList(2, 4)).containsExactly("| -" + common + "브랜드｜몰 |", "| -" + common + "브랜드｜몰 |");
        assertThat(alert).hasSize(3).endsWith("| 인기｜추천 상품" + common + "2026-12-16 10:00:00 |");
    }

    @Test
    void validThumbnailsKeepTheRequestedSizeAndMissingUrlsDoNotCreateEmptyLinks() {
        var item = HotdealEntity.builder().title("상품").img("//cdn.example.org/img|1.jpg").build();
        assertThat(MattermostFeeds.hotdeals(List.of(item)))
                .contains("| ![](https://cdn.example.org/img%7C1.jpg?d=100x100) | 상품 |");
    }
}
