package com.service.batch.service.lotto.biz;

import lombok.extern.slf4j.Slf4j;
import org.openqa.selenium.By;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.NoAlertPresentException;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.support.ui.ExpectedConditions;
import org.openqa.selenium.support.ui.WebDriverWait;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

@Component
@Slf4j
public class PensionLotteryPurchase {
    private static final String MAIN_URL = "https://www.dhlottery.co.kr/main";
    private static final int SET_TICKET_COUNT = 5;
    private static final int SET_PRICE = 5_000;
    private static final By INLINE_ALL_GROUPS = By.id("lotto720_radio_group_wrapper_all");
    private static final By OPEN_NUMBER_SELECTION = By.cssSelector(
            "[onclick='selNumberPopup()'], [onclick='selNumberPopup();']");
    private static final By AUTOMATIC_NUMBER = By.cssSelector(
            "[onclick='doAuto()'], [onclick='doAuto();']");
    private static final By VERIFY_NUMBER = By.cssSelector(
            "[onclick='doVerify()'], [onclick='doVerify();']");
    private static final By ORDER = By.cssSelector(
            "[onclick='doOrder()'], [onclick='doOrder();']");
    private static final By CONFIRM_ORDER = By.cssSelector(
            "[onclick='doOrderRequest()'], [onclick='doOrderRequest();']");
    private static final By LEGACY_RECEIPT = By.cssSelector(".buyComplete");
    private static final By CURRENT_RECEIPT = By.id("lotto720_popup_pay");

    PurchaseReceipt purchase(WebDriver driver) {
        WebDriverWait wait = new WebDriverWait(driver, Duration.ofSeconds(20));
        JavascriptExecutor js = (JavascriptExecutor) driver;

        openPurchasePage(driver, wait, js);
        selectAutomaticAllGroupSet(driver, wait, js);

        List<String> selectedTickets = wait.until(currentDriver -> {
            try {
                return readSelectedTickets(currentDriver);
            } catch (IllegalStateException e) {
                return null;
            }
        });
        String selectedRound = driver.findElement(By.id("ROUND")).getAttribute("value");
        String selectedAmount = driver.findElement(By.id("curpay")).getAttribute("value");
        validateSelectionSummary(selectedRound, selectedAmount);

        clickWithJavaScript(js, wait.until(ExpectedConditions.elementToBeClickable(ORDER)));
        completePurchaseConfirmation(driver, wait, js);

        wait.until(currentDriver -> isDisplayed(currentDriver, LEGACY_RECEIPT)
                || isDisplayed(currentDriver, CURRENT_RECEIPT));
        PurchaseReceipt receipt = readReceipt(driver, wait, selectedTickets, selectedRound, selectedAmount);
        log.info("연금복권720+ 구매 영수증 검증 완료: {}", receipt);
        return receipt;
    }

    private void openPurchasePage(WebDriver driver, WebDriverWait wait, JavascriptExecutor js) {
        driver.get(MAIN_URL);
        Set<String> windowsBeforeClick = new HashSet<>(driver.getWindowHandles());
        WebElement buyButton = wait.until(ExpectedConditions.elementToBeClickable(
                By.cssSelector(".wf720-inbox.swiper-slide-active .btnBuyPt720")));
        js.executeScript("arguments[0].click();", buyButton);

        wait.until(currentDriver -> currentDriver.getWindowHandles().size() > windowsBeforeClick.size()
                || isPensionPurchaseUrl(currentDriver.getCurrentUrl()));

        Set<String> windowsAfterClick = driver.getWindowHandles();
        windowsAfterClick.stream()
                .filter(handle -> !windowsBeforeClick.contains(handle))
                .findFirst()
                .ifPresent(handle -> driver.switchTo().window(handle));

        wait.until(currentDriver -> isPensionPurchaseUrl(currentDriver.getCurrentUrl()));
        switchToPurchaseContent(driver, wait);
    }

    private boolean isPensionPurchaseUrl(String url) {
        return url != null && (url.contains("LottoId=LP72") || url.contains("pension720"));
    }

    private void switchToPurchaseContent(WebDriver driver, WebDriverWait wait) {
        wait.until(currentDriver -> !currentDriver.findElements(By.id("ifrm_tab")).isEmpty()
                || !currentDriver.findElements(By.cssSelector("#frm input[name='BUY_NO']")).isEmpty());

        if (!driver.findElements(By.id("ifrm_tab")).isEmpty()) {
            wait.until(ExpectedConditions.frameToBeAvailableAndSwitchToIt(By.id("ifrm_tab")));
        }

        wait.until(ExpectedConditions.presenceOfElementLocated(By.cssSelector("#frm input[name='BUY_NO']")));
        wait.until(currentDriver -> {
            String round = currentDriver.findElement(By.id("ROUND")).getAttribute("value");
            String deposit = currentDriver.findElement(By.id("curdeposit")).getAttribute("value");
            return round != null && round.matches("\\d+")
                    && deposit != null && deposit.matches("\\d+")
                    && Integer.parseInt(deposit) >= SET_PRICE;
        });
    }

    private void selectAutomaticAllGroupSet(WebDriver driver, WebDriverWait wait, JavascriptExecutor js) {
        WebElement allGroups;
        if (driver.findElements(INLINE_ALL_GROUPS).isEmpty()) {
            clickWithJavaScript(js, wait.until(ExpectedConditions.elementToBeClickable(OPEN_NUMBER_SELECTION)));
            wait.until(ExpectedConditions.visibilityOfElementLocated(By.id("popup4")));
            allGroups = wait.until(ExpectedConditions.presenceOfElementLocated(By.id("group_sel0")));
        } else {
            allGroups = wait.until(ExpectedConditions.presenceOfElementLocated(INLINE_ALL_GROUPS));
        }
        if (!allGroups.isSelected()) {
            clickWithJavaScript(js, allGroups);
        }
        clickWithJavaScript(js, wait.until(ExpectedConditions.elementToBeClickable(AUTOMATIC_NUMBER)));

        wait.until(currentDriver -> {
            String autoProcess = currentDriver.findElement(By.id("auto_process")).getAttribute("value");
            String selectedNumber = currentDriver.findElement(By.id("selnum")).getAttribute("value");
            return "Y".equals(autoProcess) && selectedNumber != null && selectedNumber.matches("\\d{6}");
        });

        clickWithJavaScript(js, wait.until(ExpectedConditions.elementToBeClickable(VERIFY_NUMBER)));
    }

    static void validateSelectionSummary(String round, String amount) {
        if (round == null || !round.matches("\\d+")) {
            throw new IllegalStateException("연금복권 구매회차를 확인할 수 없습니다: " + round);
        }
        if (amount == null || !amount.matches("\\d+") || Integer.parseInt(amount) != SET_PRICE) {
            throw new IllegalStateException("연금복권 결제 예정 금액이 5,000원이 아닙니다: " + amount);
        }
    }

    private void completePurchaseConfirmation(WebDriver driver, WebDriverWait wait, JavascriptExecutor js) {
        PurchaseStep step = wait.until(this::currentPurchaseStep);
        if (step == PurchaseStep.BROWSER_CONFIRMATION) {
            driver.switchTo().alert().accept();
            step = wait.until(this::currentPurchaseStep);
        }
        if (step == PurchaseStep.PAGE_CONFIRMATION) {
            WebElement confirmation = wait.until(currentDriver -> firstDisplayed(currentDriver, CONFIRM_ORDER));
            clickWithJavaScript(js, confirmation);
        }
    }

    private PurchaseStep currentPurchaseStep(WebDriver driver) {
        try {
            driver.switchTo().alert();
            return PurchaseStep.BROWSER_CONFIRMATION;
        } catch (NoAlertPresentException ignored) {
            // Continue with the in-page confirmation used by the current desktop game.
        }

        if (firstDisplayed(driver, CONFIRM_ORDER) != null) {
            return PurchaseStep.PAGE_CONFIRMATION;
        }
        if (isDisplayed(driver, LEGACY_RECEIPT) || isDisplayed(driver, CURRENT_RECEIPT)) {
            return PurchaseStep.RECEIPT;
        }
        return null;
    }

    private WebElement firstDisplayed(WebDriver driver, By selector) {
        return driver.findElements(selector).stream()
                .filter(WebElement::isDisplayed)
                .findFirst()
                .orElse(null);
    }

    private boolean isDisplayed(WebDriver driver, By selector) {
        return firstDisplayed(driver, selector) != null;
    }

    private void clickWithJavaScript(JavascriptExecutor js, WebElement element) {
        js.executeScript("arguments[0].click();", element);
    }

    private List<String> readSelectedTickets(WebDriver driver) {
        String buyNumbers = driver.findElement(By.cssSelector("#frm input[name='BUY_NO']")).getAttribute("value");
        String buyCount = driver.findElement(By.cssSelector("#frm input[name='BUY_CNT']")).getAttribute("value");
        return parseSelectedTickets(buyNumbers, buyCount);
    }

    static List<String> parseSelectedTickets(String buyNumbers, String buyCount) {
        if (!Integer.toString(SET_TICKET_COUNT).equals(buyCount)) {
            throw new IllegalStateException("연금복권 모든 조 구매 수량이 5매가 아닙니다: " + buyCount);
        }

        List<String> tickets = Arrays.stream(buyNumbers == null ? new String[0] : buyNumbers.split(","))
                .map(String::trim)
                .filter(StringUtils::hasText)
                .toList();
        validateAllGroupSet(tickets);
        return tickets;
    }

    static void validateAllGroupSet(List<String> tickets) {
        if (tickets.size() != SET_TICKET_COUNT || tickets.stream().anyMatch(ticket -> !ticket.matches("[1-5]\\d{6}"))) {
            throw new IllegalStateException("연금복권 모든 조 5매 형식이 올바르지 않습니다: " + tickets);
        }

        Set<Character> groups = tickets.stream()
                .map(ticket -> ticket.charAt(0))
                .collect(Collectors.toCollection(LinkedHashSet::new));
        Set<String> numbers = tickets.stream()
                .map(ticket -> ticket.substring(1))
                .collect(Collectors.toSet());
        if (!groups.equals(Set.of('1', '2', '3', '4', '5')) || numbers.size() != 1) {
            throw new IllegalStateException("연금복권 1~5조가 같은 6자리 번호로 구성되지 않았습니다: " + tickets);
        }
    }

    private PurchaseReceipt readReceipt(WebDriver driver, WebDriverWait wait, List<String> selectedTickets,
                                        String selectedRound, String selectedAmount) {
        String status = text(wait, By.cssSelector(".saleRetMsg"));
        String round = optionalVisibleText(driver, By.cssSelector(".buyRound"), selectedRound);
        String orderNumber = text(wait, By.cssSelector(".orderNo"));
        String amount = optionalVisibleText(driver, By.cssSelector(".orderPay"), selectedAmount);
        String saleCount = text(wait, By.cssSelector(".saleCnt"));
        String failureCount = text(wait, By.cssSelector(".failCnt"));
        List<String> receiptTickets = driver.findElements(
                        By.cssSelector(".saleTicket .lotto720_popup_content_middle_num"))
                .stream()
                .map(WebElement::getText)
                .toList();

        return validateReceipt(status, round, orderNumber, amount, saleCount, failureCount,
                receiptTickets, selectedTickets);
    }

    private String optionalVisibleText(WebDriver driver, By selector, String fallback) {
        WebElement element = firstDisplayed(driver, selector);
        return element == null ? fallback : element.getText().trim();
    }

    private String text(WebDriverWait wait, By selector) {
        return wait.until(ExpectedConditions.visibilityOfElementLocated(selector)).getText().trim();
    }

    static PurchaseReceipt validateReceipt(String status, String round, String orderNumber, String amount,
                                           String saleCount, String failureCount, List<String> receiptTickets,
                                           List<String> selectedTickets) {
        String normalizedRound = digits(round);
        int normalizedAmount = number(amount, "구매금액");
        int normalizedSaleCount = number(saleCount, "성공매수");
        int normalizedFailureCount = number(failureCount, "실패매수");
        if (!"구매가 완료되었습니다.".equals(status)) {
            throw new IllegalStateException("연금복권 구매가 전부 완료되지 않았습니다. 상태=" + status
                    + ", 금액=" + normalizedAmount + ", 성공=" + normalizedSaleCount
                    + ", 실패=" + normalizedFailureCount);
        }
        if (!StringUtils.hasText(orderNumber)) {
            throw new IllegalStateException("연금복권 거래번호가 비어 있습니다.");
        }
        if (!StringUtils.hasText(normalizedRound)) {
            throw new IllegalStateException("연금복권 구매회차가 비어 있습니다.");
        }
        if (normalizedAmount != SET_PRICE || normalizedSaleCount != SET_TICKET_COUNT || normalizedFailureCount != 0) {
            throw new IllegalStateException("연금복권 영수증 금액 또는 매수가 예상과 다릅니다. 금액="
                    + normalizedAmount + ", 성공=" + normalizedSaleCount + ", 실패=" + normalizedFailureCount);
        }

        List<String> normalizedTickets = new ArrayList<>();
        for (String receiptTicket : receiptTickets) {
            String normalized = digits(receiptTicket);
            if (StringUtils.hasText(normalized)) {
                normalizedTickets.add(normalized);
            }
        }
        validateAllGroupSet(normalizedTickets);
        if (!new LinkedHashSet<>(selectedTickets).equals(new LinkedHashSet<>(normalizedTickets))) {
            throw new IllegalStateException("선택 번호와 연금복권 영수증 번호가 일치하지 않습니다.");
        }

        return new PurchaseReceipt(normalizedRound, orderNumber.trim(), normalizedAmount, normalizedTickets);
    }

    private static int number(String value, String label) {
        String digits = digits(value);
        if (!StringUtils.hasText(digits)) {
            throw new IllegalStateException("연금복권 " + label + "을 확인할 수 없습니다: " + value);
        }
        return Integer.parseInt(digits);
    }

    private static String digits(String value) {
        return value == null ? "" : value.replaceAll("[^0-9]", "");
    }

    public record PurchaseReceipt(String round, String orderNumber, int amount, List<String> tickets) {
        public PurchaseReceipt {
            tickets = List.copyOf(tickets);
        }

        String toMattermostMessage() {
            String formattedTickets = tickets.stream()
                    .map(ticket -> ticket.charAt(0) + "조 " + ticket.substring(1))
                    .collect(Collectors.joining(", "));
            return "✅ 연금복권720+ 구매 완료\n"
                    + "회차: " + round + "회\n"
                    + "금액: " + String.format("%,d", amount) + "원\n"
                    + "거래번호: " + orderNumber + "\n"
                    + "구매번호: " + formattedTickets;
        }
    }

    private enum PurchaseStep {
        BROWSER_CONFIRMATION,
        PAGE_CONFIRMATION,
        RECEIPT
    }
}
