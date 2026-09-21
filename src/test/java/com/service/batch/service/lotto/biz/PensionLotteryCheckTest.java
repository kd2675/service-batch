package com.service.batch.service.lotto.biz;

import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.LocalDate;
import java.util.List;

import static com.service.batch.service.lotto.biz.PensionLotteryCheck.*;
import static org.assertj.core.api.Assertions.*;

class PensionLotteryCheckTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 9, 21);
    private static final Draw DRAW = new Draw(333, LocalDate.of(2026, 9, 17), 4, "008973", "050305");

    @ParameterizedTest
    @CsvSource({
            "4조 008973,FIRST", "1조 008973,SECOND", "5조 008973,SECOND",
            "2조 108973,THIRD", "3조 118973,FOURTH", "5조 111973,FIFTH",
            "1조 111173,SIXTH", "2조 111113,SEVENTH", "4조 008974,NONE",
            "1조 050305,BONUS", "5조 050305,BONUS", "1조 000305,NONE"
    })
    void evaluatesGroupAndRightmostConsecutiveDigits(String number, Prize expected) {
        assertThat(evaluate(DRAW, parseTicket(number))).isEqualTo(expected);
    }

    @Test
    void awardsOnlyTheBonusWhenItAlsoMatchesALowerRank() {
        Draw overlap = new Draw(333, DRAW.date(), 4, "008973", "018973");
        assertThat(evaluate(overlap, parseTicket("1조 018973"))).isEqualTo(Prize.BONUS);
    }

    @Test
    void preservesZeroesAndAllowsRepeatedDigits() {
        Draw zeros = new Draw(333, DRAW.date(), 1, "000000", "000001");
        assertThat(parseTicket("1조 000000").number()).isEqualTo("000000");
        assertThat(evaluate(zeros, parseTicket("1조 000000"))).isEqualTo(Prize.FIRST);
    }

    @ParameterizedTest
    @CsvSource({"0조 123456", "6조 123456", "1조 12345", "1조 1234567", "1조 12345X", "1조 １２３４５６"})
    void rejectsMalformedTickets(String number) {
        assertThatThrownBy(() -> parseTicket(number)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void readsTheActiveLatestDrawWithoutMixingTheAdjacentSlide() {
        Draw parsed = parseDraw(drawHtml(), TODAY);
        assertThat(parsed).isEqualTo(DRAW);
    }

    @Test
    void refusesIncompleteOrMismatchedDrawsAndStalePublication() {
        assertThatThrownBy(() -> parseDraw(drawHtml().replace("class='wf-6n'>3", "class='wf-6n'>"), TODAY))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> parseDraw(drawHtml().replace("data-value='333'", "data-value='334'"), TODAY))
                .hasMessageContaining("회차 불일치");
        assertThatThrownBy(() -> parseDraw(drawHtml(), TODAY.plusDays(4))).hasMessageContaining("추첨일");
        assertThatThrownBy(() -> parseDraw(drawHtml(), DRAW.date().minusDays(1))).hasMessageContaining("추첨일");
        assertThatThrownBy(() -> new Draw(333, DRAW.date(), 4, "008973", "008973"))
                .hasMessageContaining("당첨번호 형식");
    }

    @Test
    void checksEveryMatchingTicketAndSkipsFutureAndOldRounds() {
        String rows = row(334, "1조 008973", "미추첨", 1)
                + row(333, "1조 800982", "낙첨", 1)
                + row(333, "2조 800982", "낙첨", 1)
                + row(332, "1조 008973", "낙첨", 1);
        LedgerPage page = parseLedgerPage(Jsoup.parse(ledger(rows, 1, 2)), DRAW, 1);
        assertThat(page.tickets()).hasSize(2).allMatch(t -> t.prize() == Prize.NONE);
        assertThat(page.nextPage()).isEqualTo(2);
    }

    @Test
    void preservesSeparatelyPurchasedIdenticalNumbersAndQuantity() {
        LedgerPage page = parseLedgerPage(Jsoup.parse(ledger(
                row(333, "1조 008973", "당첨", 2) + row(333, "1조 008973", "당첨", 1), 1, 0)), DRAW, 1);
        assertThat(new CheckReport(DRAW, page.tickets()).ticketCount()).isEqualTo(3);
    }

    @Test
    void followsTheNextPageAcrossAPaginationBlock() {
        String html = ledger(row(332, "1조 800982", "낙첨", 1), 10, 11)
                + "<a class='page-link' href='javascript:pageUtil.searchPaging(25,callback)'>last</a>";
        assertThat(parseLedgerPage(Jsoup.parse(html), DRAW, 10).nextPage()).isEqualTo(11);
    }

    @Test
    void refusesSkippedOrRepeatedPages() {
        String html = ledger(row(333, "1조 800982", "낙첨", 1), 1, 3);
        assertThatThrownBy(() -> parseLedgerPage(Jsoup.parse(html), DRAW, 1)).hasMessageContaining("페이지 누락");
        assertThatThrownBy(() -> parseLedgerPage(Jsoup.parse(html), DRAW, 2)).hasMessageContaining("페이지 불일치");
        assertThatThrownBy(() -> parseLedgerPage(Jsoup.parse(html.replace("class='page-link'", "class='changed'")), DRAW, 1))
                .hasMessageContaining("페이지 목록 누락");
    }

    @Test
    void stillChecksTargetTicketsWhenOnlyALaterPageContainsThem() {
        LedgerPage first = parseLedgerPage(Jsoup.parse(ledger(row(334, "1조 008973", "미추첨", 1), 1, 2)), DRAW, 1);
        assertThat(first.tickets()).isEmpty();
        assertThat(first.nextPage()).isEqualTo(2);
        LedgerPage second = parseLedgerPage(Jsoup.parse(ledger(row(333, "4조 008973", "미확인", 1), 2, 0)), DRAW, 2);
        assertThat(second.tickets()).singleElement().extracting(TicketResult::prize).isEqualTo(Prize.FIRST);
    }

    @Test
    void distinguishesAConfirmedEmptyResultFromBrokenHtml() {
        assertThat(parseLedgerPage(Jsoup.parse("<ul class='whl-body'><div class='no-list'>조회된 내역이 없습니다.</div></ul>"), DRAW, 1).tickets()).isEmpty();
        assertThatThrownBy(() -> parseLedgerPage(Jsoup.parse("<ul class='whl-body'></ul>"), DRAW, 1))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> parseLedgerPage(Jsoup.parse("<div>로그인</div>"), DRAW, 1))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> parseLedgerPage(Jsoup.parse("<ul class='whl-body'><div class='no-list'>조회된 내역이 없습니다.</div></ul>"), DRAW, 2))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void refusesWrongProductsDatesCountsAndPendingTargetDraws() {
        String html = ledger(row(333, "1조 800982", "낙첨", 1), 1, 0);
        for (String invalid : List.of(html.replace("연금복권720+", "로또6/45"),
                html.replace("2026-09-17", "2026-09-24"), html.replace("낙첨", "미추첨"),
                html.replace("낙첨", "알 수 없음"), html.replace("class='whl-txt'>1</span>", "class='whl-txt'>0</span>"))) {
            assertThatThrownBy(() -> parseLedgerPage(Jsoup.parse(invalid), DRAW, 1))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void rejectsContradictoryOfficialResultsButComparesUncheckedTickets() {
        assertThatThrownBy(() -> validateOfficialResult("낙첨", Prize.SEVENTH)).hasMessageContaining("불일치");
        assertThatThrownBy(() -> validateOfficialResult("당첨", Prize.NONE)).hasMessageContaining("불일치");
        validateOfficialResult("미확인", Prize.BONUS);
        validateOfficialResult("미확인", Prize.NONE);
    }

    @Test
    void reportsNoPurchaseSeparatelyFromLosingTickets() {
        assertThat(new CheckReport(DRAW, List.of()).toMattermostMessage())
                .contains("333회", "008973", "050305", "구매가 없습니다").doesNotContain("낙첨");
        List<TicketResult> tickets = List.of(new TicketResult(parseTicket("1조 800982"), 5, Prize.NONE, "낙첨"));
        assertThat(new CheckReport(DRAW, tickets).toMattermostMessage())
                .contains("확인: 5매", "낙첨: 5매", "일시금 합계(세전): 0원");
    }

    @Test
    void reportsAnnuitiesSeparatelyFromCashAndNotesUncheckedTickets() {
        CheckReport report = new CheckReport(DRAW, List.of(
                new TicketResult(parseTicket("1조 008973"), 2, Prize.SECOND, "당첨"),
                new TicketResult(parseTicket("1조 050305"), 1, Prize.BONUS, "미확인"),
                new TicketResult(parseTicket("1조 111113"), 5, Prize.SEVENTH, "당첨")));
        assertThat(report.toMattermostMessage()).contains("확인: 8매", "2등: 2매", "보너스: 1매",
                "월 100만원 × 10년", "일시금 합계(세전): 5,000원", "미확인인 티켓");
    }

    private static String drawHtml() {
        return "<input id='opt_val' value='333'><ul id='psltEpsdDiv'><button data-value='333'>333</button></ul>"
                + "<div id='swiperDiv'><div class='swiper-slide-prev'><span class='psltEpsd'>332</span></div>"
                + "<div class='swiper-slide-active'><span class='psltEpsd'>333</span>"
                + "<div class='result-date'>2026.09.17 추첨</div>"
                + "<div class='result-wfBall'><div class='wfBall-rank'>1등</div><span class='pension-jo'>4</span>"
                + balls("008973") + "</div><div class='result-wfBall'><div class='wfBall-rank'>보너스</div>"
                + balls("050305") + "</div></div></div>";
    }

    private static String balls(String value) {
        StringBuilder html = new StringBuilder();
        for (int i = 0; i < 6; i++) html.append("<span class='wf-").append(i + 1).append("n'>")
                .append(value.charAt(i)).append("</span>");
        return html.toString();
    }

    private static String row(int round, String ticket, String status, int quantity) {
        return "<li class='whl-row'>" + cell("col-name", "연금복권720+") + cell("col-th", "" + round)
                + cell("col-date2", "2026-09-17") + "<div class='col-num'><span class='barcd'>" + ticket + "</span></div>"
                + cell("col-ea", "" + quantity) + cell("col-result", status) + "</li>";
    }

    private static String cell(String name, String value) {
        // Hidden mobile labels deliberately contain other text: only .whl-txt is data.
        return "<div class='" + name + "'><span class='whl-tit'>라벨</span><span class='whl-txt'>" + value + "</span></div>";
    }

    private static String ledger(String rows, int page, int next) {
        return "<ul class='whl-body'>" + rows + "</ul><div id='pagenation0'><input class='pageNum' value='" + page + "'>"
                + "<a class='page-link' href='javascript:pageUtil.searchPaging(" + page + ",callback)'>" + page + "</a>"
                + (next == 0 ? "" : "<a class='page-link' href='javascript:pageUtil.searchPaging(" + next + ",callback)'>Next</a>")
                + "</div>";
    }
}
