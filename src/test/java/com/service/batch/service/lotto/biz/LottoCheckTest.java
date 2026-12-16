package com.service.batch.service.lotto.biz;

import com.service.batch.service.webhook.api.dto.WebhookDTO;
import com.service.batch.utils.MattermostUnconfirmedException;
import com.service.batch.utils.MattermostUtil;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;
import org.openqa.selenium.WebDriver;

import java.time.LocalDate;
import java.util.List;

import static com.service.batch.service.lotto.biz.LottoCheck.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class LottoCheckTest {
    private static final LocalDate DATE = LocalDate.of(2026, 12, 12);
    private static final Draw DRAW = new Draw(1000, DATE, List.of(1, 2, 3, 4, 5, 6), 7);
    private static final String WINNER = "01 2 03 4 05 6";
    private static final String LOSER = "11 12 13 14 15 16";

    @Test
    void takesRoundDateAndNumbersFromTheSameLatestSlideAndExcludesPlus() {
        String html = slide(999) + slide(1000) + slide(1000);
        assertThat(parseDraw(Jsoup.parse(html), DATE.plusDays(4))).isEqualTo(DRAW);
        for (String invalid : List.of(html.replace("1000회", "999회"), html.replace(">7<", ">01<"),
                html.replace(">7<", ">46<"), html.replace("plus", "other"),
                html + slide(1000).replace(">7<", ">08<"))) {
            assertThatThrownBy(() -> parseDraw(Jsoup.parse(invalid), DATE)).isInstanceOf(IllegalStateException.class);
        }
        assertThatThrownBy(() -> parseDraw(Jsoup.parse(html), DATE.plusDays(8))).hasMessageContaining("추첨일");
    }

    @Test
    void evaluatesAllRanksByNumericValueAndKeepsSeparateIdenticalPurchases() {
        String html = game(WINNER) + game("01 2 3 4 5 07") + game("1 2 3 4 5 8") + game("1 2 3 4 7 9")
                + game("1 2 3 7 8 9") + game("1 2 7 8 9 10") + game(WINNER);
        var games = parseGames(Jsoup.parse(html), purchase(7, "당첨"), DRAW);
        assertThat(games.stream().map(DRAW::rank)).containsExactly(1, 2, 3, 4, 5, 0, 1);
        assertThat(DRAW.report(games)).contains("1000회", "총 7게임 · 당첨 6게임", "낙첨", "보너스 7");
        assertThat(DRAW.report(List.of())).contains("구매가 없습니다").doesNotContain("낙첨");
    }

    @Test
    void neverReportsPartialInvalidOrContradictoryTickets() {
        for (String malformed : List.of("1 2 3 4 5", "01 1 3 4 5 6", "0 2 3 4 5 6", "1 2 3 4 5 46", "1 2 3 4 5 X")) {
            assertThatThrownBy(() -> parseGames(Jsoup.parse(game(WINNER) + game(malformed)),
                    purchase(2, "당첨"), DRAW)).isInstanceOf(IllegalStateException.class);
        }
        assertThatThrownBy(() -> parseGames(Jsoup.parse(game(WINNER)), purchase(2, "당첨"), DRAW))
                .hasMessageContaining("게임 수");
        assertThatThrownBy(() -> parseGames(Jsoup.parse(game(WINNER)), purchase(1, "낙첨"), DRAW))
                .hasMessageContaining("불일치");
        assertThatThrownBy(() -> parseGames(Jsoup.parse(game(LOSER)), purchase(1, "미추첨"), DRAW))
                .hasMessageContaining("불일치");
        assertThat(parseGames(Jsoup.parse(game(LOSER)), purchase(1, "미확인"), DRAW)).hasSize(1);
    }

    @Test
    void readsEveryMatchingRowAndRequiresContiguousPages() {
        String html = ledger(row(1001) + row(1000) + row(999) + row(1000));
        var page = parsePage(Jsoup.parse(html), DRAW, 1);
        assertThat(page.purchases()).extracting(Purchase::index).containsExactly(1, 3);
        assertThat(page.next()).isEqualTo(2);
        for (var invalid : List.of(html.replace("로또6/45", "연금복권720+"), html.replace("2026-12-12", "2026-12-05"),
                html.replace("Paging(2,", "Paging(3,"), html.replace("value='1'", "value='2'"))) {
            assertThatThrownBy(() -> parsePage(Jsoup.parse(invalid), DRAW, 1)).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void distinguishesAnEmptyLedgerFromMissingMarkup() {
        var empty = Jsoup.parse(ledger("<li class='no-list'>조회된 내역이 없습니다.</li>"));
        assertThat(parsePage(empty, DRAW, 1).purchases()).isEmpty();
        assertThatThrownBy(() -> parsePage(empty, DRAW, 2)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> parsePage(Jsoup.parse(ledger("")), DRAW, 1)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void lookupFailureClosesBrowserAndOnlyRepliesToOriginalWebhook() {
        var messages = mock(MattermostUtil.class);
        var service = spy(new LottoServiceImpl(messages, null, null, null));
        var request = new WebhookDTO();
        var driver = mock(WebDriver.class);
        doReturn(driver).when(service).createWebDriver();
        service.checkBob(request);
        verify(driver).quit();
        verify(messages).sendWebhookChannel(contains("확인하지 못했습니다"), same(request));
        verifyNoMoreInteractions(messages);
    }

    @Test
    void neverRetriesUnconfirmedDeliveryOrSendsWebhookReportsToScheduledChannel() {
        var messages = mock(MattermostUtil.class);
        var service = spy(new LottoServiceImpl(messages, null, null, null));
        var request = new WebhookDTO();
        doReturn("보고서").when(service).latestLottoReport();
        doThrow(new MattermostUnconfirmedException()).when(messages).sendWebhookChannel("보고서", request);
        assertThatThrownBy(() -> service.checkBob(request)).isInstanceOf(MattermostUnconfirmedException.class);
        verify(messages).sendWebhookChannel("보고서", request);
        verifyNoMoreInteractions(messages);
        service.check();
        verify(messages).send(eq("보고서"), anyString());
    }

    private static Purchase purchase(int count, String status) {
        return new Purchase(0, 1000, count, status, "barcode");
    }

    private static String slide(int round) {
        return "<div class='lt645-inbox' data-ltepsd='" + round + "'><div class='lt645-round'>" + round
                + "회</div><div class='lt645-date'>2026.12.12</div><div class='lt645-list'>"
                + balls(WINNER, "lt-ball") + "<figure class='lt-ball plus'></figure><span class='lt-ball'>7</span></div></div>";
    }

    private static String game(String numbers) {
        return "<div class='ticket-num-wrap'>" + balls(numbers, "ticket-num-in") + "</div>";
    }

    private static String balls(String numbers, String type) {
        StringBuilder out = new StringBuilder();
        for (var n : numbers.split(" ")) out.append("<span class='").append(type).append("'>").append(n).append("</span>");
        return out.toString();
    }

    private static String row(int round) {
        return "<li class='whl-row'>" + cell("name", "로또6/45") + cell("th", String.valueOf(round))
                + cell("date2", DATE.toString()) + cell("ea", "5") + cell("result", "낙첨")
                + "<span class='barcd'>barcode</span></li>";
    }

    private static String cell(String name, String value) {
        return "<div class='col-" + name + "'><span class='whl-txt'>" + value + "</span></div>";
    }

    private static String ledger(String rows) {
        return "<ul class='whl-body'>" + rows + "</ul><div id='pagenation0'><input class='pageNum' value='1'>"
                + "<a class='page-link' href='javascript:pageUtil.searchPaging(1,cb)'>1</a>"
                + "<a class='page-link' href='javascript:pageUtil.searchPaging(2,cb)'>2</a></div>";
    }
}
