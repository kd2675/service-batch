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

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;

/** Read-only latest draw check. No message is sent until every matching ledger row is verified. */
final class LottoCheck {
    private static final String DRAW = ".lt645-inbox[data-ltepsd]";
    private static final String ROWS = ".whl-body > .whl-row";
    private static final By CONTENT = By.cssSelector(ROWS + ", .whl-body > .no-list");
    private static final By POPUP = By.cssSelector(
            "#Lotto645TicketP, #popupLayerTicket, #popupTicket, #layerTicket, #ticketPopup, #popupLottoTicket");
    private static final String GAMES = ".ticket-num-wrap, .lotto-ticket-row, .ticket-row";
    private static final Pattern PAGE = Pattern.compile("pageUtil\\.searchPaging\\(([0-9]+),");
    private static final Pattern ROUND = Pattern.compile("(?:제\\s*)?([1-9][0-9]*)\\s*회?");
    private final WebDriver driver;
    private final WebDriverWait wait;

    LottoCheck(WebDriver driver) {
        this.driver = driver;
        this.wait = new WebDriverWait(driver, Duration.ofSeconds(15));
    }

    String check() {
        driver.get("https://www.dhlottery.co.kr/main");
        wait.until(ExpectedConditions.presenceOfElementLocated(By.cssSelector(DRAW + " .lt-ball")));
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));
        Draw draw = parseDraw(Jsoup.parse(driver.getPageSource()), today);
        driver.get("https://www.dhlottery.co.kr/mypage/mylotteryledger");
        awaitLedger();
        new Select(driver.findElement(By.id("ltGdsSelect"))).selectByValue("LO40");
        new Select(driver.findElement(By.id("ltWnResultSelect"))).selectByValue("");
        // Include the entire sale week even when the check runs days after the draw.
        date("srchStrDt", draw.date().minusDays(7));
        date("srchEndDt", today);
        reload(driver.findElement(By.id("btnSrch")));

        var tickets = new ArrayList<List<Integer>>();
        for (int number = 1; number <= 1000; number++) {
            if (!"LO40".equals(driver.findElement(By.id("ltGdsSelect")).getAttribute("value"))
                    || !"".equals(driver.findElement(By.id("ltWnResultSelect")).getAttribute("value"))) {
                throw new IllegalStateException("로또 구매내역 조회 조건 불일치");
            }
            var page = parsePage(Jsoup.parse(driver.getPageSource()), draw, number);
            for (var purchase : page.purchases()) {
                var row = driver.findElements(By.cssSelector(ROWS)).get(purchase.index());
                if (!purchase.equals(purchase(Jsoup.parse(row.getDomProperty("outerHTML")).selectFirst(".whl-row"),
                        purchase.index()))) throw new IllegalStateException("구매내역 변경 감지");
                tickets.addAll(readTicket(row, purchase, draw));
            }
            if (page.next() == 0) return draw.report(tickets);
            WebElement next = driver.findElements(By.cssSelector("#pagenation0 a.page-link")).stream()
                    .filter(a -> pageNumber(a.getAttribute("href")) == page.next()).findFirst().orElseThrow();
            reload(next);
        }
        throw new IllegalStateException("구매내역 조회 미완료");
    }

    private void date(String id, LocalDate date) {
        var input = driver.findElement(By.id(id));
        input.clear();
        input.sendKeys(date.toString());
        if (!date.toString().equals(input.getAttribute("value"))) throw new IllegalStateException("조회 기간 설정 실패");
    }

    private void reload(WebElement action) {
        var previous = driver.findElement(CONTENT);
        action.click();
        wait.until(ExpectedConditions.stalenessOf(previous));
        awaitLedger();
    }

    private void awaitLedger() {
        wait.until(ExpectedConditions.presenceOfElementLocated(CONTENT));
        wait.until(d -> idle());
    }

    private boolean idle() {
        return Boolean.TRUE.equals(((JavascriptExecutor) driver).executeScript(
                "return !window.jQuery || window.jQuery.active === 0;"));
    }

    private List<List<Integer>> readTicket(WebElement row, Purchase purchase, Draw draw) {
        if (visiblePopup() != null) throw new IllegalStateException("이전 티켓이 닫히지 않았습니다");
        row.findElement(By.cssSelector(".barcd")).click();
        WebElement popup = wait.until(d -> {
            var current = visiblePopup();
            return current != null && current.findElements(By.cssSelector(GAMES)).size() >= purchase.quantity()
                    && idle() ? current : null;
        });
        var games = parseGames(Jsoup.parse(popup.getDomProperty("outerHTML")), purchase, draw);
        popup.findElement(By.cssSelector(".btn-pop-close, .close-btn, button.close, input[value='닫기']")).click();
        wait.until(d -> visiblePopup() == null);
        return games;
    }

    private WebElement visiblePopup() {
        var visible = driver.findElements(POPUP).stream().filter(WebElement::isDisplayed).toList();
        if (visible.size() > 1) throw new IllegalStateException("티켓 팝업 중복");
        return visible.isEmpty() ? null : visible.getFirst();
    }

    static Draw parseDraw(Document doc, LocalDate today) {
        var slides = doc.select(DRAW);
        int latest = slides.stream().mapToInt(slide -> round(slide.attr("data-ltepsd"))).max().orElseThrow();
        Draw result = null;
        for (var slide : slides) {
            if (round(slide.attr("data-ltepsd")) != latest) continue;
            if (round(text(slide, ".lt645-round")) != latest) throw new IllegalStateException("당첨 회차 불일치");
            LocalDate date = LocalDate.parse(text(slide, ".lt645-date").replace('.', '-'));
            if (date.isAfter(today) || date.isBefore(today.minusDays(7))) {
                throw new IllegalStateException("최신 추첨일 확인 불가");
            }
            var list = required(slide, ".lt645-list");
            var cells = list.select("span.lt-ball");
            var numbers = numbers(cells, 7);
            if (required(list, ".lt-ball.plus").nextElementSibling() != cells.getLast()) {
                throw new IllegalStateException("보너스 번호 위치 오류");
            }
            var draw = new Draw(latest, date, List.copyOf(numbers.subList(0, 6)), numbers.getLast());
            if (result != null && !result.equals(draw)) throw new IllegalStateException("동일 회차 당첨번호 불일치");
            result = draw;
        }
        return result;
    }

    static Page parsePage(Document doc, Draw draw, int expectedPage) {
        var body = required(doc, ".whl-body");
        var rows = doc.select(ROWS);
        if (rows.isEmpty()) {
            if (expectedPage != 1 || !text(body, ".no-list").equals("조회된 내역이 없습니다.")) {
                throw new IllegalStateException("구매내역 조회 미완료");
            }
            return new Page(List.of(), 0);
        }
        int current = Integer.parseInt(required(doc, "#pagenation0 .pageNum").val());
        if (current != expectedPage) throw new IllegalStateException("구매내역 페이지 불일치");
        var pages = doc.select("#pagenation0 a.page-link").stream().map(a -> pageNumber(a.attr("href"))).toList();
        int next = pages.stream().mapToInt(Integer::intValue).filter(n -> n > current).min().orElse(0);
        if (!pages.contains(current) || (next != 0 && next != current + 1)) {
            throw new IllegalStateException("구매내역 페이지 누락");
        }
        var purchases = new ArrayList<Purchase>();
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            if (!text(row, ".col-name .whl-txt").replace(" ", "").equals("로또6/45")) {
                throw new IllegalStateException("복권 상품 불일치");
            }
            if (round(text(row, ".col-th .whl-txt")) != draw.round()) continue;
            if (!text(row, ".col-date2 .whl-txt").equals(draw.date().toString())) {
                throw new IllegalStateException("구매내역의 추첨일 불일치");
            }
            purchases.add(purchase(row, i));
        }
        return new Page(purchases, next);
    }

    private static Purchase purchase(Element row, int index) {
        int count = Integer.parseInt(text(row, ".col-ea .whl-txt"));
        if (count <= 0) throw new IllegalStateException("게임 수 오류");
        return new Purchase(index, round(text(row, ".col-th .whl-txt")), count, text(row, ".col-result .whl-txt"),
                text(row, ".barcd"));
    }

    static List<List<Integer>> parseGames(Document popup, Purchase purchase, Draw draw) {
        var rows = popup.select(".ticket-num-wrap");
        if (rows.isEmpty()) rows = popup.select(".lotto-ticket-row, .ticket-row");
        if (draw.round() != purchase.round() || rows.size() != purchase.quantity()) {
            throw new IllegalStateException("구매 회차 또는 게임 수 불일치");
        }
        var games = new ArrayList<List<Integer>>();
        for (var row : rows) {
            var cells = row.select(".ticket-num-in");
            if (cells.isEmpty()) cells = row.select(".number, span[class*='num']");
            games.add(numbers(cells, 6));
        }
        boolean won = games.stream().anyMatch(game -> draw.rank(game) > 0);
        String status = purchase.status();
        if (!status.equals("미확인") && !status.equals(won ? "당첨" : "낙첨")) {
            throw new IllegalStateException("구매내역의 당첨 표시와 번호 비교 결과 불일치");
        }
        return games;
    }

    private static List<Integer> numbers(List<Element> elements, int count) {
        var values = new ArrayList<Integer>();
        for (var element : elements) {
            String value = element.text().strip();
            if (!value.matches("[0-9]{1,2}")) throw new IllegalStateException("로또 번호 형식 오류");
            int number = Integer.parseInt(value);
            if (number < 1 || number > 45) throw new IllegalStateException("로또 번호 범위 오류");
            values.add(number);
        }
        if (values.size() != count || new HashSet<>(values).size() != count) {
            throw new IllegalStateException("로또 번호 누락 또는 중복");
        }
        return List.copyOf(values);
    }

    private static int pageNumber(String href) {
        var matcher = PAGE.matcher(href);
        if (!matcher.find()) throw new IllegalStateException("구매내역 페이지 링크 오류");
        return Integer.parseInt(matcher.group(1));
    }

    private static int round(String value) {
        var matcher = ROUND.matcher(value.strip());
        if (!matcher.matches()) throw new IllegalStateException("로또 회차 형식 오류");
        return Integer.parseInt(matcher.group(1));
    }

    private static Element required(Element parent, String selector) {
        var matches = parent.select(selector);
        if (matches.size() != 1) throw new IllegalStateException("로또 정보 누락 또는 중복");
        return matches.getFirst();
    }

    private static String text(Element parent, String selector) {
        return required(parent, selector).text().strip();
    }

    record Page(List<Purchase> purchases, int next) {}
    record Purchase(int index, int round, int quantity, String status, String barcode) {}

    record Draw(int round, LocalDate date, List<Integer> main, int bonus) {
        int rank(List<Integer> game) {
            return switch ((int) game.stream().filter(main::contains).count()) {
                case 6 -> 1;
                case 5 -> game.contains(bonus) ? 2 : 3;
                case 4 -> 4;
                case 3 -> 5;
                default -> 0;
            };
        }

        String report(List<List<Integer>> games) {
            String header = "**로또 6/45 · " + round + "회** · " + date + " 추첨\n당첨번호 " + main + " · 보너스 " + bonus + "\n";
            if (games.isEmpty()) return header + "해당 회차에 확인된 구매가 없습니다.";
            var details = new StringBuilder();
            int won = 0;
            for (int i = 0; i < games.size(); i++) {
                var game = games.get(i);
                int rank = rank(game);
                if (rank > 0) won++;
                details.append("\n").append(i + 1).append(". ").append(game)
                        .append(" · 일치 ").append(game.stream().filter(main::contains).toList())
                        .append(game.contains(bonus) ? " + 보너스" : "")
                        .append(" · ").append(rank == 0 ? "낙첨" : "**" + rank + "등**");
            }
            return header + "총 " + games.size() + "게임 · 당첨 " + won + "게임" + details;
        }
    }
}
