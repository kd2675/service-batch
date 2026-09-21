package com.service.batch.service.lotto.biz;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.openqa.selenium.By;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.support.ui.ExpectedConditions;
import org.openqa.selenium.support.ui.Select;
import org.openqa.selenium.support.ui.WebDriverWait;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Latest published draw only; never opens a purchase or prize-claim action. */
@Component
public class PensionLotteryCheck {
    private static final String RESULT_URL = "https://www.dhlottery.co.kr/pt720/result";
    private static final String LEDGER_URL = "https://www.dhlottery.co.kr/mypage/mylotteryledger";
    private static final By LEDGER_CONTENT = By.cssSelector(".whl-body > .whl-row, .whl-body > .no-list");
    private static final Pattern PAGE_LINK = Pattern.compile("pageUtil\\.searchPaging\\((\\d+),");
    private static final Pattern TICKET = Pattern.compile("([1-5])조\\s*([0-9]{6})");
    private static final DateTimeFormatter DRAW_DATE = DateTimeFormatter.ofPattern("yyyy.MM.dd");

    CheckReport check(WebDriver driver) {
        WebDriverWait wait = new WebDriverWait(driver, Duration.ofSeconds(20));
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));
        driver.get(RESULT_URL);
        wait.until(ExpectedConditions.presenceOfElementLocated(
                By.cssSelector("#swiperDiv .swiper-slide-active .wf-6n")));
        Draw draw = parseDraw(driver.getPageSource(), today);

        driver.get(LEDGER_URL);
        waitForLedger(driver, wait);
        new Select(driver.findElement(By.id("ltGdsSelect"))).selectByValue("LP72");
        new Select(driver.findElement(By.id("ltWnResultSelect"))).selectByValue("");
        // The site's default one-week window misses tickets bought the Friday before a Thursday draw.
        // Use an explicit 90-day window: the site's '3 months' button can exceed its 90-day limit.
        setDate(driver, "srchStrDt", today.minusDays(89));
        setDate(driver, "srchEndDt", today);
        WebElement previous = driver.findElement(LEDGER_CONTENT);
        click(driver, driver.findElement(By.id("btnSrch")));
        wait.until(ExpectedConditions.stalenessOf(previous));
        waitForLedger(driver, wait);

        List<TicketResult> tickets = new ArrayList<>();
        int expectedPage = 1;
        while (true) {
            if (!new Select(driver.findElement(By.id("ltGdsSelect"))).getFirstSelectedOption()
                    .getAttribute("value").equals("LP72")) {
                throw new IllegalStateException("연금복권 구매내역 필터 불일치");
            }
            Document snapshot = Jsoup.parse(driver.getPageSource());
            LedgerPage page = parseLedgerPage(snapshot, draw, expectedPage);
            tickets.addAll(page.tickets());
            if (page.nextPage() == 0) {
                return new CheckReport(draw, tickets);
            }
            if (expectedPage >= 1000) {
                throw new IllegalStateException("구매내역 페이지 한도 초과: 전체 조회를 완료하지 못했습니다");
            }
            previous = driver.findElement(LEDGER_CONTENT);
            int next = page.nextPage();
            WebElement nextLink = driver.findElements(By.cssSelector("#pagenation0 a.page-link")).stream()
                    .filter(link -> pageNumber(link.getAttribute("href")) == next)
                    .findFirst().orElseThrow(() -> new IllegalStateException("다음 구매내역 페이지 링크 없음"));
            click(driver, nextLink);
            wait.until(ExpectedConditions.stalenessOf(previous));
            waitForLedger(driver, wait);
            expectedPage = next;
        }
    }

    private void setDate(WebDriver driver, String id, LocalDate value) {
        WebElement input = driver.findElement(By.id(id));
        input.clear();
        input.sendKeys(value.toString());
        if (!value.toString().equals(input.getAttribute("value"))) {
            throw new IllegalStateException("구매내역 조회 기간 설정 실패");
        }
    }

    private void click(WebDriver driver, WebElement element) {
        ((JavascriptExecutor) driver).executeScript("arguments[0].scrollIntoView({block:'center'});", element);
        element.click();
    }

    private void waitForLedger(WebDriver driver, WebDriverWait wait) {
        wait.until(ExpectedConditions.presenceOfElementLocated(LEDGER_CONTENT));
        wait.until(d -> Boolean.TRUE.equals(((JavascriptExecutor) d).executeScript(
                "return !!window.jQuery && window.jQuery.active === 0;")));
    }

    static Draw parseDraw(String html, LocalDate today) {
        Document document = Jsoup.parse(html);
        Element slide = required(document, "#swiperDiv .swiper-slide-active");
        int round = positiveInteger(text(slide, ".psltEpsd"));
        int latest = document.select("#psltEpsdDiv button[data-value]").stream()
                .mapToInt(e -> positiveInteger(e.attr("data-value"))).max()
                .orElseThrow(() -> new IllegalStateException("연금복권 당첨 회차 목록 없음"));
        if (round != latest || !Integer.toString(round).equals(required(document, "#opt_val").attr("value"))) {
            throw new IllegalStateException("연금복권 최신 당첨 회차 불일치");
        }
        String dateText = text(slide, ".result-date");
        if (!dateText.matches("[0-9]{4}\\.[0-9]{2}\\.[0-9]{2} 추첨")) {
            throw new IllegalStateException("연금복권 추첨일 형식 오류");
        }
        LocalDate date = LocalDate.parse(dateText.substring(0, 10), DRAW_DATE);
        if (date.isAfter(today) || date.isBefore(today.minusDays(7))) {
            throw new IllegalStateException("연금복권 최신 추첨 결과가 아직 게시되지 않았거나 추첨일이 잘못되었습니다");
        }
        List<Element> blocks = slide.select(".result-wfBall");
        if (blocks.size() != 2 || !text(blocks.get(0), ".wfBall-rank").equals("1등")
                || !text(blocks.get(1), ".wfBall-rank").equals("보너스")) {
            throw new IllegalStateException("연금복권 당첨번호/보너스 영역 오류");
        }
        return new Draw(round, date, positiveInteger(text(blocks.get(0), ".pension-jo")),
                digits(blocks.get(0)), digits(blocks.get(1)));
    }

    private static String digits(Element block) {
        StringBuilder digits = new StringBuilder();
        for (int i = 1; i <= 6; i++) {
            String digit = text(block, ".wf-" + i + "n");
            if (!digit.matches("[0-9]")) throw new IllegalStateException("연금복권 당첨번호 자릿수 오류");
            digits.append(digit);
        }
        return digits.toString();
    }

    static LedgerPage parseLedgerPage(Document document, Draw draw, int expectedPage) {
        Element body = required(document, ".whl-body");
        List<Element> rows = body.select(".whl-row");
        if (rows.isEmpty()) {
            if (expectedPage != 1 || !text(body, ".no-list").equals("조회된 내역이 없습니다.")) {
                throw new IllegalStateException("구매내역 조회 결과를 확인할 수 없습니다");
            }
            return new LedgerPage(List.of(), 0);
        }
        int actualPage = positiveInteger(required(document, "#pagenation0 .pageNum").attr("value"));
        if (actualPage != expectedPage) throw new IllegalStateException("구매내역 페이지 불일치");
        List<TicketResult> results = new ArrayList<>();
        for (Element row : rows) {
            if (!text(row, ".col-name .whl-txt").equals("연금복권720+")) {
                throw new IllegalStateException("연금복권 이외의 구매내역이 조회되었습니다");
            }
            int round = positiveInteger(text(row, ".col-th .whl-txt"));
            if (round != draw.round()) continue;
            if (!text(row, ".col-date2 .whl-txt").equals(draw.date().toString())) {
                throw new IllegalStateException("구매내역과 당첨번호의 추첨일 불일치");
            }
            Ticket ticket = parseTicket(text(row, ".col-num .barcd"));
            int quantity = positiveInteger(text(row, ".col-ea .whl-txt"));
            Prize prize = evaluate(draw, ticket);
            String official = text(row, ".col-result .whl-txt");
            validateOfficialResult(official, prize);
            results.add(new TicketResult(ticket, quantity, prize, official));
        }
        List<Integer> pages = document.select("#pagenation0 a.page-link").stream()
                .map(e -> pageNumber(e.attr("href"))).toList();
        if (!pages.contains(actualPage)) throw new IllegalStateException("구매내역 페이지 목록 누락");
        int next = pages.stream().mapToInt(Integer::intValue).filter(n -> n > actualPage).min().orElse(0);
        if (next != 0 && next != actualPage + 1) throw new IllegalStateException("구매내역 페이지 누락");
        return new LedgerPage(results, next);
    }

    static Ticket parseTicket(String value) {
        Matcher matcher = TICKET.matcher(value.strip());
        if (!matcher.matches()) throw new IllegalStateException("연금복권 구매번호 형식 오류");
        return new Ticket(Integer.parseInt(matcher.group(1)), matcher.group(2));
    }

    static Prize evaluate(Draw draw, Ticket ticket) {
        if (ticket.number().equals(draw.number())) {
            return ticket.group() == draw.group() ? Prize.FIRST : Prize.SECOND;
        }
        // Only the highest prize is payable, including a bonus that overlaps lower suffix prizes.
        if (ticket.number().equals(draw.bonus())) return Prize.BONUS;
        int suffix = 0;
        for (int i = 5; i >= 0 && ticket.number().charAt(i) == draw.number().charAt(i); i--) suffix++;
        return switch (suffix) {
            case 5 -> Prize.THIRD;
            case 4 -> Prize.FOURTH;
            case 3 -> Prize.FIFTH;
            case 2 -> Prize.SIXTH;
            case 1 -> Prize.SEVENTH;
            default -> Prize.NONE;
        };
    }

    static void validateOfficialResult(String official, Prize prize) {
        if (!List.of("당첨", "낙첨", "미확인").contains(official)) {
            throw new IllegalStateException("연금복권 당첨결과 확인 불가: " + official);
        }
        if ((official.equals("낙첨") && prize != Prize.NONE) || (official.equals("당첨") && prize == Prize.NONE)) {
            throw new IllegalStateException("연금복권 번호 비교와 사이트 당첨결과 불일치");
        }
    }

    private static int pageNumber(String href) {
        Matcher matcher = PAGE_LINK.matcher(href == null ? "" : href);
        if (!matcher.find()) throw new IllegalStateException("구매내역 페이지 링크 형식 오류");
        return positiveInteger(matcher.group(1));
    }

    private static Element required(Element parent, String selector) {
        List<Element> matches = parent.select(selector);
        if (matches.size() != 1) throw new IllegalStateException("연금복권 화면 요소 누락/중복: " + selector);
        return matches.get(0);
    }

    private static String text(Element parent, String selector) { return required(parent, selector).text().strip(); }

    private static int positiveInteger(String value) {
        if (!value.matches("[1-9][0-9]*")) throw new IllegalStateException("연금복권 숫자 형식 오류");
        return Integer.parseInt(value);
    }

    record Draw(int round, LocalDate date, int group, String number, String bonus) {
        Draw {
            if (round <= 0 || date == null || group < 1 || group > 5 || number == null || bonus == null
                    || !number.matches("[0-9]{6}") || !bonus.matches("[0-9]{6}") || number.equals(bonus)) {
                throw new IllegalStateException("연금복권 당첨번호 형식 오류");
            }
        }
    }

    record Ticket(int group, String number) {
        Ticket {
            if (group < 1 || group > 5 || number == null || !number.matches("[0-9]{6}")) {
                throw new IllegalStateException("연금복권 구매번호 형식 오류");
            }
        }
        String display() { return group + "조 " + number; }
    }

    enum Prize {
        FIRST("1등", "월 700만원 × 20년", 0), SECOND("2등", "월 100만원 × 10년", 0),
        BONUS("보너스", "월 100만원 × 10년", 0), THIRD("3등", "1,000,000원", 1_000_000),
        FOURTH("4등", "100,000원", 100_000), FIFTH("5등", "50,000원", 50_000),
        SIXTH("6등", "5,000원", 5_000), SEVENTH("7등", "1,000원", 1_000), NONE("낙첨", "0원", 0);
        final String label;
        final String amount;
        final long cash;
        Prize(String label, String amount, long cash) { this.label = label; this.amount = amount; this.cash = cash; }
    }

    record TicketResult(Ticket ticket, int quantity, Prize prize, String official) { }
    record LedgerPage(List<TicketResult> tickets, int nextPage) { }

    record CheckReport(Draw draw, List<TicketResult> tickets) {
        CheckReport { tickets = List.copyOf(tickets); }
        int ticketCount() { return tickets.stream().mapToInt(TicketResult::quantity).sum(); }
        String toMattermostMessage() {
            StringBuilder message = new StringBuilder("🎟️ 연금복권720+ 당첨 확인\n\n")
                    .append(draw.round()).append("회 · 추첨일 ").append(draw.date()).append('\n')
                    .append("1등: ").append(draw.group()).append("조 ").append(draw.number()).append('\n')
                    .append("보너스: 각조 ").append(draw.bonus()).append("\n\n");
            if (tickets.isEmpty()) {
                return message.append("최근 90일 구매내역에 해당 회차 구매가 없습니다.").toString();
            }
            message.append("확인: ").append(ticketCount()).append("매\n");
            for (Prize prize : Prize.values()) {
                int count = tickets.stream().filter(t -> t.prize() == prize).mapToInt(TicketResult::quantity).sum();
                if (count > 0) message.append("- ").append(prize.label).append(": ").append(count)
                        .append("매 (1매당 ").append(prize.amount).append(")\n");
            }
            long cash = tickets.stream().mapToLong(t -> t.prize().cash * t.quantity()).sum();
            message.append("일시금 합계(세전): ").append(String.format(Locale.KOREA, "%,d원", cash)).append('\n');
            if (tickets.stream().anyMatch(t -> List.of(Prize.FIRST, Prize.SECOND, Prize.BONUS).contains(t.prize()))) {
                message.append("연금식 당첨금은 위 월 지급액·기간으로 별도 표시했습니다(세전).\n");
            }
            message.append("\n| 구매번호 | 매수 | 판정 |\n|---|---:|---|\n");
            for (TicketResult ticket : tickets.stream().limit(50).toList()) {
                message.append("| ").append(ticket.ticket().display()).append(" | ").append(ticket.quantity())
                        .append(" | ").append(ticket.prize().label).append(" |\n");
            }
            if (tickets.size() > 50) message.append("상세는 처음 50건 표시, 위 합계는 전체 구매내역 기준입니다.\n");
            if (tickets.stream().anyMatch(t -> t.official().equals("미확인"))) {
                message.append("사이트에서 미확인인 티켓은 공개 당첨번호 비교로 판정했습니다.\n");
            }
            return message.toString();
        }
    }
}
