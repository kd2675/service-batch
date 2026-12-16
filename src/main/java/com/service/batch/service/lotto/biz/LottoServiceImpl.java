package com.service.batch.service.lotto.biz;

import com.service.batch.api.batch.dispatch.BatchPurchaseGuard;
import com.service.batch.service.webhook.api.dto.WebhookDTO;
import com.service.batch.utils.MattermostUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.openqa.selenium.*;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.SessionNotCreatedException;
import org.openqa.selenium.chrome.ChromeOptions;
import org.openqa.selenium.support.ui.ExpectedConditions;
import org.openqa.selenium.support.ui.Select;
import org.openqa.selenium.support.ui.WebDriverWait;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.*;
import java.util.NoSuchElementException;

@Service
@Slf4j
@RequiredArgsConstructor
public class LottoServiceImpl implements LottoService {
    private static final int LOTTO_PURCHASE_AMOUNT = 5_000;
    private static final int PENSION_PURCHASE_AMOUNT = 5_000;
    private static final int WEEKLY_PURCHASE_AMOUNT = LOTTO_PURCHASE_AMOUNT + PENSION_PURCHASE_AMOUNT;
    private static final String LOTTO_CHANNEL_ID = "5zqu88zsef83x8kj86igsqe1wa";

    private final MattermostUtil mattermostUtil;
    private final PensionLotteryPurchase pensionLotteryPurchase;
    private final PensionLotteryCheck pensionLotteryCheck;
    private final ObjectProvider<BatchPurchaseGuard> purchaseGuardProvider;

    @Value("${lotto.username:}")
    private String lottoUsername;

    @Value("${lotto.password:}")
    private String lottoPassword;

    @Override
    public void account() {
        WebDriver driver = createWebDriver();
        WebDriverWait wait = new WebDriverWait(driver, Duration.ofSeconds(10));

        try {
            login(driver, wait);

            account(driver, wait, WEEKLY_PURCHASE_AMOUNT);
        } catch (Exception e) {
            log.error("예치금 조회 실패", e);
            throw asRuntimeException("예치금 조회 실패", e);
        } finally {
            driver.quit();
        }
    }

    @Override
    public void buy() {
        executePurchase("buy", this::buyLotto);
    }

    private void buyLotto() {
        WebDriver driver = createWebDriver();
        WebDriverWait wait = new WebDriverWait(driver, Duration.ofSeconds(10));

        try {
            login(driver, wait);


            account(driver, wait, LOTTO_PURCHASE_AMOUNT);


            buy(driver, wait);
        } catch (Exception e) {
            log.error("로또 구매 실패", e);
            throw asRuntimeException("로또 구매 실패", e);
        } finally {
            driver.quit();
        }
    }

    @Override
    public void buyPension() {
        executePurchase("buyPension", this::buyPensionLotto);
    }

    private void buyPensionLotto() {
        WebDriver driver = createWebDriver();
        WebDriverWait wait = new WebDriverWait(driver, Duration.ofSeconds(10));

        try {
            login(driver, wait);
            account(driver, wait, PENSION_PURCHASE_AMOUNT);

            PensionLotteryPurchase.PurchaseReceipt receipt = pensionLotteryPurchase.purchase(driver);
            mattermostUtil.send(receipt.toMattermostMessage(), LOTTO_CHANNEL_ID);
        } catch (Exception e) {
            log.error("연금복권720+ 구매 또는 영수증 검증 실패", e);
            mattermostUtil.send("❌ 연금복권720+ 구매 또는 영수증 검증 실패: " + e.getMessage(), LOTTO_CHANNEL_ID);
            throw asRuntimeException("연금복권720+ 구매 또는 영수증 검증 실패", e);
        } finally {
            driver.quit();
        }
    }

    private void executePurchase(String jobType, Runnable purchase) {
        BatchPurchaseGuard guard = purchaseGuardProvider.getIfAvailable();
        if (guard == null) {
            purchase.run();
        } else {
            guard.execute(jobType, purchase);
        }
    }

    @Override
    public void checkPension() {
        WebDriver driver;
        try {
            driver = createWebDriver();
        } catch (SessionNotCreatedException e) {
            log.warn("Chrome session creation failed before the pension result lookup; retrying once");
            driver = createWebDriver();
        }
        try {
            login(driver, new WebDriverWait(driver, Duration.ofSeconds(10)));
            PensionLotteryCheck.CheckReport report = pensionLotteryCheck.check(driver);
            mattermostUtil.send(report.toMattermostMessage(), LOTTO_CHANNEL_ID);
            log.info("연금복권720+ {}회 확인 완료: {}매", report.draw().round(), report.ticketCount());
        } catch (Exception e) {
            log.error("연금복권720+ 당첨 확인 실패", e);
            throw asRuntimeException("연금복권720+ 당첨 확인 실패", e);
        } finally {
            driver.quit();
        }
    }

    @Override
    public void check() {
        mattermostUtil.send(latestLottoReport(), LOTTO_CHANNEL_ID);
    }

    @Override
    public void checkBob(WebhookDTO request) {
        String reply;
        try {
            reply = latestLottoReport();
        } catch (RuntimeException error) {
            log.warn("Lotto check unavailable: {}", error.getClass().getSimpleName());
            reply = "로또 당첨번호 또는 구매 내역을 확인하지 못했습니다. 잠시 후 다시 시도해 주세요.";
        }
        // An unconfirmed send must propagate to the webhook delivery guard without a retry.
        mattermostUtil.sendWebhookChannel(reply, request);
    }

    String latestLottoReport() {
        WebDriver driver = createWebDriver();
        try {
            login(driver, new WebDriverWait(driver, Duration.ofSeconds(10)));
            return new LottoCheck(driver).check();
        } finally {
            driver.quit();
        }
    }

    WebDriver createWebDriver() {
        ChromeOptions options = new ChromeOptions();
        options.addArguments("--headless");
        options.addArguments("--no-sandbox");
        options.addArguments("--disable-dev-shm-usage");
        options.addArguments("--window-size=1920,1080");
        return new ChromeDriver(options);
    }


    private void login(WebDriver driver, WebDriverWait wait) {
        if (!StringUtils.hasText(lottoUsername) || !StringUtils.hasText(lottoPassword)) {
            throw new IllegalStateException("LOTTO_USERNAME and LOTTO_PASSWORD must be configured");
        }

        driver.get("https://www.dhlottery.co.kr");
        driver.navigate().to("https://www.dhlottery.co.kr/login");

        // 1. 아이디 입력
        WebElement idElement = wait.until(ExpectedConditions.presenceOfElementLocated(By.id("inpUserId")));
        idElement.sendKeys(lottoUsername);

        // 2. 비밀번호 입력
        WebElement pwElement = wait.until(ExpectedConditions.presenceOfElementLocated(By.id("inpUserPswdEncn")));
        pwElement.sendKeys(lottoPassword);

        // 3. 로그인 버튼 클릭
        WebElement loginButton = wait.until(ExpectedConditions.elementToBeClickable(By.id("btnLogin")));
        loginButton.click();

        // 4. 로그인 완료 대기 및 성공 여부 확인
        wait.until(ExpectedConditions.or(
                ExpectedConditions.urlContains("/main"),
                ExpectedConditions.presenceOfElementLocated(By.linkText("로그아웃"))
        ));
    }

    private void account(WebDriver driver, WebDriverWait wait, int requiredBalance) {
        driver.get("https://www.dhlottery.co.kr/mypage/home");

        try {
            // 예치금 정보 조회
            // 마이페이지 로드 대기
            Thread.sleep(2000);

            // 총 예치금 추출
            WebElement totalAmtElement = wait.until(ExpectedConditions.presenceOfElementLocated(By.id("totalAmt")));
            String totalAmtText = totalAmtElement.getText().replace(",", "").replace("원", "").trim();
            int balance = Integer.parseInt(totalAmtText);

            log.info("예치금 잔액: {}", balance);
            mattermostUtil.send("예치금 잔액 : " + balance, "5zqu88zsef83x8kj86igsqe1wa");

            if (requiredBalance > balance) {
                //잔액부족
                throw new BalanceError(requiredBalance, balance);
            }
        } catch (InterruptedException e) {
            log.error("예치금 조회 중 오류 > {}", e);
            throw new RuntimeException(e);
        }
    }

    private void buy(WebDriver driver, WebDriverWait wait) {
        JavascriptExecutor js = (JavascriptExecutor) driver;

        try {
            // 1️⃣ 메인 페이지 접속
            log.info("🌐 메인 페이지 접속 중...");
            driver.get("https://www.dhlottery.co.kr/main");
            Thread.sleep(5000);  // 페이지 완전 로딩 대기

            // 2️⃣ 현재 페이지의 로또6/45 바로구매 버튼으로 구매 페이지 이동
            log.info("🎯 로또645 구매 페이지로 이동 중...");
            findAndClickLt645Button(driver, wait, js);

            // 4️⃣ 게임 페이지 로드 대기 (새 창이 열릴 수 있음)
            log.info("🔄 게임 페이지 로드 대기 중...");
            Thread.sleep(3000);

            // 새 창이 열렸는지 확인
            Set<String> windowHandles = driver.getWindowHandles();
            log.info("📋 현재 열린 창 개수: {}", windowHandles.size());

            if (windowHandles.size() > 1) {
                // 새 창으로 전환
                String mainWindow = driver.getWindowHandle();
                for (String handle : windowHandles) {
                    if (!handle.equals(mainWindow)) {
                        driver.switchTo().window(handle);
                        log.info("🔄 새 창으로 전환됨");
                        break;
                    }
                }
            }

            // URL 확인 (TotalGame.jsp 또는 game645 포함 확인)
            WebDriverWait longWait = new WebDriverWait(driver, Duration.ofSeconds(20));
            longWait.until(driver1 -> {
                String currentUrl = driver1.getCurrentUrl();
                boolean isCorrectPage = currentUrl.contains("TotalGame.jsp") ||
                        currentUrl.contains("game645") ||
                        currentUrl.contains("LottoId=LO40");
                log.debug("URL 확인 중: {} (조건 충족: {})", currentUrl, isCorrectPage);
                return isCorrectPage;
            });

            String finalUrl = driver.getCurrentUrl();
            log.info("✅ 게임 페이지 로드 완료! URL: {}", finalUrl);

            // 5️⃣ 팝업 처리
            handlePopups(driver, wait);

            // 6️⃣ 로또 번호 자동 생성 및 구매
            performLottoPurchase(driver, wait, js);

            log.info("🎉 로또645 구매 프로세스 완료!");
            mattermostUtil.send("✅ 로또645 구매 완료", "5zqu88zsef83x8kj86igsqe1wa");

        } catch (Exception e) {
            log.error("❌ 구매 프로세스 중 오류 발생: {}", e.getMessage(), e);
            log.error("현재 URL: {}", driver.getCurrentUrl());

            // 스크린샷 저장 시도 (디버깅용)
            try {
                String pageSource = driver.getPageSource();
                log.debug("페이지 소스 길이: {}", pageSource.length());
            } catch (Exception ex) {
                log.warn("페이지 소스 가져오기 실패");
            }

            mattermostUtil.send("❌ 로또645 구매 실패: " + e.getMessage(), "5zqu88zsef83x8kj86igsqe1wa");
            throw new RuntimeException("로또645 구매 프로세스 실패", e);
        }
    }

    /**
     * 로또645 바로구매 버튼 찾기 및 클릭
     */
    private WebElement findAndClickLt645Button(WebDriver driver, WebDriverWait wait, JavascriptExecutor js) throws Exception {
        log.info("🔍 로또645 바로구매 버튼 탐색 시작...");

        // 1. Swiper 초기화 대기 (추가 대기 시간)
        Thread.sleep(2000);
        log.info("⏳ Swiper 초기화 대기 완료");

        // 2. 페이지 상단으로 스크롤
        js.executeScript("window.scrollTo(0, 0);");
        Thread.sleep(1000);

        WebElement buyButton = null;

        // 3. 다양한 선택자로 버튼 찾기 시도
        String[] selectors = {
                ".lt645-inbox.swiper-slide-active .btnBuyLt645", // 최신 로또6/45 슬라이드 버튼
                ".lt645-inbox .btnBuyLt645",                   // 로또645 영역 내의 버튼
                "button.btnBuyLt645",                          // 일반 버튼
                "#btnMoLtgmPrchs",                             // 모바일 바로구매 버튼
                "//button[contains(@class, 'btnBuyLt645')]",   // XPath로 버튼 클래스 검색
                ".lottery-box .btnBuyLt645"                    // lottery-box 내부 버튼
        };

        for (int i = 0; i < selectors.length; i++) {
            try {
                log.info("🔍 시도 {}/{}: {}", i + 1, selectors.length, selectors[i]);

                WebElement element;
                if (selectors[i].startsWith("//")) {
                    element = wait.until(ExpectedConditions.presenceOfElementLocated(By.xpath(selectors[i])));
                } else {
                    element = wait.until(ExpectedConditions.presenceOfElementLocated(By.cssSelector(selectors[i])));
                }

                // 요소가 실제로 표시되고 클릭 가능한지 확인
                if (element.isDisplayed() && element.isEnabled()) {
                    buyButton = element;
                    log.info("✅ 바로구매 버튼 발견! 선택자: {}", selectors[i]);
                    break;
                } else {
                    log.warn("⚠️ 버튼을 찾았으나 표시되지 않거나 비활성화됨");
                }
            } catch (Exception e) {
                log.debug("❌ 선택자 {} 실패: {}", selectors[i], e.getMessage());
                if (i == selectors.length - 1) {
                    log.error("❌ 모든 선택자로 버튼을 찾을 수 없습니다");

                    // 디버깅: 현재 페이지의 버튼들 확인
                    try {
                        List<WebElement> allButtons = driver.findElements(By.tagName("button"));
                        log.info("📋 페이지에서 발견된 버튼 수: {}", allButtons.size());
                        for (int idx = 0; idx < Math.min(allButtons.size(), 10); idx++) {
                            WebElement btn = allButtons.get(idx);
                            log.info("  - 버튼 {}: class='{}', text='{}'",
                                    idx + 1,
                                    btn.getAttribute("class"),
                                    btn.getText().substring(0, Math.min(20, btn.getText().length()))
                            );
                        }
                    } catch (Exception debugEx) {
                        log.error("디버깅 실패: {}", debugEx.getMessage());
                    }

                    throw new RuntimeException("로또645 바로구매 버튼을 찾을 수 없습니다", e);
                }
            }
        }

        if (buyButton == null) {
            throw new RuntimeException("바로구매 버튼이 null입니다");
        }

        // 4. 버튼 클릭 시도
        log.info("📍 바로구매 버튼 클릭 시도...");
        boolean clickSuccess = false;

        // 방법 1: JavaScript 스크롤 후 클릭
        try {
            js.executeScript("arguments[0].scrollIntoView({behavior: 'smooth', block: 'center'});", buyButton);
            Thread.sleep(1000);
            js.executeScript("arguments[0].click();", buyButton);
            clickSuccess = true;
            log.info("✅ JavaScript 클릭 성공!");
        } catch (Exception e) {
            log.warn("⚠️ JavaScript 클릭 실패: {}", e.getMessage());
        }

        // 방법 2: Actions 클래스로 클릭
        if (!clickSuccess) {
            try {
                org.openqa.selenium.interactions.Actions actions = new org.openqa.selenium.interactions.Actions(driver);
                actions.moveToElement(buyButton).click().perform();
                clickSuccess = true;
                log.info("✅ Actions 클릭 성공!");
            } catch (Exception e) {
                log.warn("⚠️ Actions 클릭 실패: {}", e.getMessage());
            }
        }

        // 방법 3: 일반 클릭
        if (!clickSuccess) {
            try {
                buyButton.click();
                clickSuccess = true;
                log.info("✅ 일반 클릭 성공!");
            } catch (Exception e) {
                log.error("❌ 모든 클릭 방법 실패: {}", e.getMessage());
                throw new RuntimeException("버튼 클릭 실패", e);
            }
        }

        Thread.sleep(3000);
        log.info("🎯 버튼 클릭 완료, 페이지 전환 대기 중...");
        return buyButton;
    }

    private RuntimeException asRuntimeException(String message, Exception cause) {
        if (cause instanceof RuntimeException runtimeException) {
            return runtimeException;
        }
        return new RuntimeException(message, cause);
    }

    /**
     * 팝업 처리 (경고창, 안내창 등)
     */
    private void handlePopups(WebDriver driver, WebDriverWait wait) {
        try {
            log.info("🔍 팝업 확인 중...");
            JavascriptExecutor js = (JavascriptExecutor) driver;

            // popupLayerAlert 처리
            try {
                WebElement popupAlert = driver.findElement(By.id("popupLayerAlert"));
                if (isElementDisplayed(popupAlert)) {
                    log.warn("🔔 경고 팝업 감지됨. 닫기 시도...");
                    WebElement confirmBtn = popupAlert.findElement(By.cssSelector("input[value='확인']"));
                    js.executeScript("arguments[0].click();", confirmBtn);
                    log.info("✅ 경고 팝업 닫기 완료!");
                    Thread.sleep(1000);
                }
            } catch (NoSuchElementException e) {
                log.info("ℹ️ 경고 팝업 없음");
            }
        } catch (Exception e) {
            log.warn("⚠️ 팝업 처리 중 오류: {}", e.getMessage());
        }
    }

    /**
     * 엘리먼트 표시 여부 확인
     */
    private boolean isElementDisplayed(WebElement element) {
        try {
            return element.isDisplayed();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 로또 번호 자동 생성 및 구매 프로세스
     */
    private void performLottoPurchase(WebDriver driver, WebDriverWait wait, JavascriptExecutor js) throws Exception {
        log.info("🎮 로또 구매 프로세스 시작...");

        // 현재 URL 확인
        String currentUrl = driver.getCurrentUrl();
        log.info("📍 현재 페이지: {}", currentUrl);

        // 페이지 로딩 대기
        Thread.sleep(3000);

        try {
            // TotalGame.jsp 페이지인 경우
            if (currentUrl.contains("TotalGame.jsp")) {
                log.info("🎯 TotalGame.jsp 페이지에서 구매 진행");
                performPurchaseOnTotalGamePage(driver, wait, js);
            } else {
                // 기존 game645 페이지인 경우
                log.info("🎯 game645 페이지에서 구매 진행");
                performPurchaseOnGame645Page(driver, wait, js);
            }

            log.info("✨ 로또645 구매 완료!");

        } catch (Exception e) {
            log.error("❌ 구매 프로세스 실패: {}", e.getMessage());

            // 디버깅: 페이지 소스 확인
            try {
                log.info("🔍 페이지 요소 분석 중...");

                // input 요소들 찾기
                List<WebElement> inputs = driver.findElements(By.tagName("input"));
                log.info("📋 페이지의 input 요소 수: {}", inputs.size());
                for (int i = 0; i < Math.min(inputs.size(), 20); i++) {
                    WebElement input = inputs.get(i);
                    log.info("  Input {}: id='{}', type='{}', name='{}'",
                            i + 1,
                            input.getAttribute("id"),
                            input.getAttribute("type"),
                            input.getAttribute("name")
                    );
                }

                // select 요소들 찾기
                List<WebElement> selects = driver.findElements(By.tagName("select"));
                log.info("📋 페이지의 select 요소 수: {}", selects.size());
                for (int i = 0; i < selects.size(); i++) {
                    WebElement select = selects.get(i);
                    log.info("  Select {}: id='{}', name='{}'",
                            i + 1,
                            select.getAttribute("id"),
                            select.getAttribute("name")
                    );
                }

                // button 요소들 찾기
                List<WebElement> buttons = driver.findElements(By.tagName("button"));
                log.info("📋 페이지의 button 요소 수: {}", buttons.size());
                for (int i = 0; i < Math.min(buttons.size(), 20); i++) {
                    WebElement button = buttons.get(i);
                    String text = button.getText();
                    log.info("  Button {}: id='{}', class='{}', text='{}'",
                            i + 1,
                            button.getAttribute("id"),
                            button.getAttribute("class"),
                            text.length() > 20 ? text.substring(0, 20) : text
                    );
                }

            } catch (Exception debugEx) {
                log.error("디버깅 정보 수집 실패: {}", debugEx.getMessage());
            }

            throw e;
        }
    }

    /**
     * TotalGame.jsp 페이지에서 구매 진행
     */
    private void performPurchaseOnTotalGamePage(WebDriver driver, WebDriverWait wait, JavascriptExecutor js) throws Exception {
        log.info("🎲 TotalGame.jsp 방식으로 구매 진행");

        // 페이지 로딩 대기
        Thread.sleep(3000);

        // iframe 찾기 및 전환
        log.info("🔍 iframe 찾는 중...");
        try {
            // ifrm_tab iframe으로 전환
            WebElement iframe = wait.until(ExpectedConditions.presenceOfElementLocated(By.id("ifrm_tab")));
            driver.switchTo().frame(iframe);
            log.info("✅ iframe (game645.do)으로 전환 완료!");
            Thread.sleep(2000);
        } catch (Exception e) {
            log.error("❌ iframe 전환 실패: {}", e.getMessage());
            throw new RuntimeException("iframe을 찾을 수 없습니다", e);
        }

        // 이제 iframe 내부에서 기존 game645 페이지 로직 실행
        log.info("🎮 iframe 내부 game645 페이지에서 구매 진행...");
        performPurchaseOnGame645Page(driver, wait, js);

        // iframe에서 나오기
        driver.switchTo().defaultContent();
        log.info("✅ iframe에서 메인 페이지로 복귀");
    }

    /**
     * 기존 game645 페이지에서 구매 진행
     */
    private void performPurchaseOnGame645Page(WebDriver driver, WebDriverWait wait, JavascriptExecutor js) throws Exception {
        log.info("🎲 game645 방식으로 구매 진행");

        // 1. 자동번호발급 선택 (있는 경우만)
        log.info("1️⃣ 자동번호발급 탭 찾기...");
        try {
            WebElement autoTab = driver.findElement(By.id("num2"));
            if (autoTab.isDisplayed()) {
                js.executeScript("arguments[0].click();", autoTab);
                Thread.sleep(1000);
                log.info("✅ 자동번호발급 탭 클릭 완료!");
            }
        } catch (Exception e) {
            log.info("ℹ️ 자동번호발급 탭 없음 (이미 자동으로 설정되어 있을 수 있음)");
        }

        // 2. 구매 수량 선택 (5장)
        log.info("2️⃣ 구매 수량 선택 중 (5장)...");
        try {
            WebElement quantitySelect = wait.until(ExpectedConditions.presenceOfElementLocated(By.id("amoundApply")));
            Select select = new Select(quantitySelect);
            select.selectByValue("5");
            Thread.sleep(500);
            log.info("✅ 구매 수량 선택 완료!");
        } catch (Exception e) {
            log.warn("⚠️ 수량 선택 실패, 기본값 사용: {}", e.getMessage());
        }

        // 3. 번호 확인 버튼 클릭 (있는 경우만)
        log.info("3️⃣ 번호 확인 버튼 찾기...");
        try {
            WebElement selectNumBtn = driver.findElement(By.id("btnSelectNum"));
            if (selectNumBtn.isDisplayed()) {
                js.executeScript("arguments[0].click();", selectNumBtn);
                Thread.sleep(2000);
                log.info("✅ 번호 확인 완료!");
            }
        } catch (Exception e) {
            log.info("ℹ️ 번호 확인 버튼 없음 (단순화된 구매 프로세스일 수 있음)");
        }

        // 4. 구매하기 버튼 클릭
        log.info("4️⃣ 구매하기 버튼 클릭...");
        try {
            WebElement buyBtn = wait.until(ExpectedConditions.elementToBeClickable(By.id("btnBuy")));
            js.executeScript("arguments[0].click();", buyBtn);
            Thread.sleep(2000);
            log.info("✅ 구매하기 클릭 완료!");
        } catch (Exception e) {
            log.error("❌ 구매하기 버튼 클릭 실패: {}", e.getMessage());
            throw new RuntimeException("구매하기 버튼을 찾을 수 없습니다", e);
        }

        // 5. 구매 확인 레이어에서 실제 구매 확정
        log.info("5️⃣ 구매 확인 팝업 처리...");
        try {
            WebElement finalConfirmBtn = wait.until(ExpectedConditions.elementToBeClickable(
                    By.xpath("//*[@id='popupLayerConfirm']//input[@value='확인']")));
            js.executeScript("arguments[0].click();", finalConfirmBtn);
            log.info("✅ 구매 확인 완료!");
        } catch (Exception e) {
            throw new RuntimeException("구매 확인 팝업을 처리할 수 없습니다", e);
        }

        // 6. 구매 영수증이 표시되어야만 성공으로 판정
        log.info("6️⃣ 구매 완료 영수증 확인...");
        try {
            WebElement receipt = wait.until(ExpectedConditions.visibilityOfElementLocated(By.id("popReceipt")));
            if (!receipt.getText().contains("구매내역 확인")) {
                throw new IllegalStateException("구매 완료 영수증 내용을 확인할 수 없습니다");
            }
            WebElement closeLayer = wait.until(ExpectedConditions.elementToBeClickable(By.id("closeLayer")));
            js.executeScript("arguments[0].click();", closeLayer);
            log.info("✅ 구매 완료 영수증 확인 및 닫기 완료!");
        } catch (Exception e) {
            throw new RuntimeException("구매 완료 영수증을 확인할 수 없습니다", e);
        }

        log.info("✨ game645 구매 프로세스 완료!");
    }

//        // 자동번호발급 버튼 찾기
//        WebElement autoNumberBtn = wait.until(ExpectedConditions.elementToBeClickable(By.xpath("//*[contains(text(),'자동번호발급')]")));
//        autoNumberBtn.click();
//
//        // 구매 개수 선택
//        Select selectCount = new Select(driver.findElement(By.tagName("select")));
//        int COUNT = 1; // 구매 개수
//        selectCount.selectByValue(String.valueOf(COUNT));
//
//        // 확인 버튼 클릭 (스크롤 후 강제 클릭)
//        WebElement confirmBtn = wait.until(ExpectedConditions.presenceOfElementLocated(By.xpath("//input[@type='button' and contains(@value, '확인')]")));
//        ((JavascriptExecutor) driver).executeScript("arguments[0].scrollIntoView(true);", confirmBtn);
//        ((JavascriptExecutor) driver).executeScript("arguments[0].click();", confirmBtn);
//
//        // 구매하기 클릭
//        WebElement buyBtn = wait.until(ExpectedConditions.elementToBeClickable(By.xpath("//input[@type='button' and contains(@value, '구매하기')]")));
//        ((JavascriptExecutor) driver).executeScript("arguments[0].click();", buyBtn);

    // 최종 확인 버튼 클릭 (다른 요소 방해 체크)
//        WebElement finalConfirmBtn = wait.until(ExpectedConditions.presenceOfElementLocated(By.xpath("//input[@type='button' and contains(@value, '확인')]")));
//        ((JavascriptExecutor) driver).executeScript("arguments[0].scrollIntoView(true);", finalConfirmBtn);
//        ((JavascriptExecutor) driver).executeScript("arguments[0].click();", finalConfirmBtn);
//
//
//        // 레이어 닫기
//        WebElement closeLayerBtn = wait.until(ExpectedConditions.elementToBeClickable(By.cssSelector("input[name='closeLayer']")));
//        ((JavascriptExecutor) driver).executeScript("arguments[0].click();", closeLayerBtn);


//        driver.get("https://ol.dhlottery.co.kr/olotto/game/game645.do");
//
//        JavascriptExecutor js = (JavascriptExecutor) driver;
//
//        try {
//            WebElement finalConfirmOrCancelBtn = wait.until(ExpectedConditions.elementToBeClickable(By.xpath("//input[@type='button' and contains(@value, '확인')]")));
//            js.executeScript("arguments[0].click();", finalConfirmOrCancelBtn);
///*            WebElement alertButton = wait.until(ExpectedConditions.elementToBeClickable(By.xpath("//button[@value='확인']")));
//            js.executeScript("arguments[0].click();", alertButton);*/
//        } catch (Exception e) {
//            log.error("비정상적인 방법 팝업 없음");
//        }

//        try {
//            WebElement alertButton = wait.until(ExpectedConditions.elementToBeClickable(By.xpath("//*[@value='확인']")));
//            alertButton.click();
//        } catch (Exception e) {
//            log.error("비정상적인 방법 팝업 없음");
//        }

//        WebElement autoNumberBtn = wait.until(ExpectedConditions.elementToBeClickable(By.xpath("//*[text()='자동번호발급']")));
//        js.executeScript("arguments[0].click();", autoNumberBtn);
//
//        Select selectCount = new Select(driver.findElement(By.tagName("select")));
//        int COUNT = 5; //
//        selectCount.selectByValue(String.valueOf(COUNT));
//
//        WebElement finalConfirmOrCancelBtn = wait.until(ExpectedConditions.elementToBeClickable(By.xpath("//input[@type='button' and contains(@value, '확인')]")));
//        js.executeScript("arguments[0].click();", finalConfirmOrCancelBtn);
//

    /// /        WebElement buyBtn = wait.until(ExpectedConditions.elementToBeClickable(By.xpath("//*[text()='구매하기']")));
//        WebElement buyBtn = wait.until(ExpectedConditions.elementToBeClickable(By.xpath("//input[@type='button' and contains(@value, '구매하기')]")));
//        js.executeScript("arguments[0].click();", buyBtn);
//
//        try {
//            Thread.sleep(2000);
//        } catch (InterruptedException e) {
//            throw new RuntimeException(e);
//        }
//
//        WebElement finalConfirmOrCancelBtn1 = wait.until(ExpectedConditions.elementToBeClickable(By.xpath("//input[@type='button' and contains(@value, '확인') or contains(@value, '취소')]")));
//        js.executeScript("arguments[0].click();", finalConfirmOrCancelBtn1);
//
//        WebElement closeLayerBtn = wait.until(ExpectedConditions.elementToBeClickable(By.xpath("//input[@name='closeLayer']")));
//        js.executeScript("arguments[0].click();", closeLayerBtn);

//        mattermostUtil.send("구매 완료", "5zqu88zsef83x8kj86igsqe1wa");

    public class BalanceError extends RuntimeException {
        public BalanceError(int requiredBalance, int balance) {
            super("예치금 잔액이 부족합니다. 필요: " + requiredBalance + "원, 현재: " + balance + "원");
            mattermostUtil.send(getMessage(), LOTTO_CHANNEL_ID);
        }
    }
}
