package com.service.batch.service.lotto.biz;

import com.service.batch.api.batch.dispatch.BatchPurchaseGuard;
import com.service.batch.utils.MattermostUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openqa.selenium.By;
import org.openqa.selenium.SessionNotCreatedException;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PensionLotteryCheckServiceTest {
    private final WebDriver driver = mock(WebDriver.class);
    private final MattermostUtil messages = mock(MattermostUtil.class);
    private final PensionLotteryCheck checker = mock(PensionLotteryCheck.class);
    private final PensionLotteryPurchase purchase = mock(PensionLotteryPurchase.class);
    private final LottoServiceImpl service = spy(new LottoServiceImpl(messages, purchase, checker,
            new StaticListableBeanFactory().getBeanProvider(BatchPurchaseGuard.class)));

    @BeforeEach
    void setUp() {
        doReturn(driver).when(service).createWebDriver();
        ReflectionTestUtils.setField(service, "lottoUsername", "existing-test-user");
        ReflectionTestUtils.setField(service, "lottoPassword", "existing-test-password");
    }

    private void allowLogin() {
        WebElement input = mock(WebElement.class);
        when(driver.findElement(any(By.class))).thenReturn(input);
        when(input.isDisplayed()).thenReturn(true);
        when(input.isEnabled()).thenReturn(true);
        when(driver.getCurrentUrl()).thenReturn("https://www.dhlottery.co.kr/main");
        when(driver.navigate()).thenReturn(mock(WebDriver.Navigation.class));
    }

    @Test
    void reusesLoginAndPublishesOnlyACompleteCheckThenQuits() {
        allowLogin();
        var report = new PensionLotteryCheck.CheckReport(new PensionLotteryCheck.Draw(
                333, LocalDate.of(2026, 9, 17), 4, "008973", "050305"), List.of());
        when(checker.check(driver)).thenReturn(report);
        service.checkPension();
        verify(checker).check(driver);
        verify(messages).send(report.toMattermostMessage(), "5zqu88zsef83x8kj86igsqe1wa");
        verify(driver).quit();
        verifyNoInteractions(purchase);
    }

    @Test
    void propagatesLookupFailureWithoutASuccessMessageAndQuits() {
        allowLogin();
        when(checker.check(driver)).thenThrow(new IllegalStateException("회차 불일치"));
        assertThatThrownBy(service::checkPension).hasMessageContaining("회차 불일치");
        verifyNoInteractions(messages, purchase);
        verify(driver).quit();
        verify(service).createWebDriver();
    }

    @Test
    void retriesOnlyBrowserCreationBeforeLookup() {
        allowLogin();
        doThrow(new SessionNotCreatedException("browser unavailable"))
                .doReturn(driver).when(service).createWebDriver();
        var report = new PensionLotteryCheck.CheckReport(new PensionLotteryCheck.Draw(
                333, LocalDate.of(2026, 9, 17), 4, "008973", "050305"), List.of());
        when(checker.check(driver)).thenReturn(report);

        service.checkPension();

        verify(service, times(2)).createWebDriver();
        verify(checker).check(driver);
        verify(messages).send(report.toMattermostMessage(), "5zqu88zsef83x8kj86igsqe1wa");
        verify(driver).quit();
        verifyNoInteractions(purchase);
    }

    @Test
    void closesBrowserOnLoginFailureWithoutChecking() {
        ReflectionTestUtils.setField(service, "lottoPassword", "");
        assertThatThrownBy(service::checkPension).hasMessageContaining("LOTTO_PASSWORD");
        verifyNoInteractions(messages, purchase, checker);
        verify(driver).quit();
    }
}
