package com.service.batch.service.lotto.biz;

import com.service.batch.api.batch.dispatch.BatchPurchaseGuard;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import com.service.batch.utils.MattermostUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentCaptor;
import org.openqa.selenium.OutputType;
import org.openqa.selenium.TakesScreenshot;
import org.openqa.selenium.WebDriver;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Opt-in, read-only real Chrome lookup. No Spring context, purchases, DB or external messages. */
@EnabledIfEnvironmentVariable(named = "RUN_PENSION_BROWSER_QA", matches = "true")
class PensionLotteryLiveTest {
    @Test
    void logsInWithExistingConfigurationAndChecksRealPurchases() throws Exception {
        MattermostUtil messages = mock(MattermostUtil.class);
        PensionLotteryCheck checker = spy(new PensionLotteryCheck());
        LottoServiceImpl service = new LottoServiceImpl(messages, mock(PensionLotteryPurchase.class), checker,
                new StaticListableBeanFactory().getBeanProvider(BatchPurchaseGuard.class));
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties properties = yaml.getObject();
        StandardEnvironment environment = new StandardEnvironment();
        ReflectionTestUtils.setField(service, "lottoUsername",
                environment.resolveRequiredPlaceholders(properties.getProperty("lotto.username")));
        ReflectionTestUtils.setField(service, "lottoPassword",
                environment.resolveRequiredPlaceholders(properties.getProperty("lotto.password")));
        Path output = Path.of("build", "pension-browser-qa");
        Files.createDirectories(output);
        doAnswer(invocation -> {
            WebDriver driver = invocation.getArgument(0);
            try {
                PensionLotteryCheck.CheckReport report = (PensionLotteryCheck.CheckReport) invocation.callRealMethod();
                Files.writeString(output.resolve("report.txt"), report.toMattermostMessage());
                Files.write(output.resolve("ledger.png"), ((TakesScreenshot) driver).getScreenshotAs(OutputType.BYTES));
                assertThat(report.draw().round()).isPositive();
                return report;
            } catch (Exception | AssertionError e) {
                Files.write(output.resolve("failure.png"), ((TakesScreenshot) driver).getScreenshotAs(OutputType.BYTES));
                throw e;
            }
        }).when(checker).check(any());
        service.checkPension();
        ArgumentCaptor<String> report = ArgumentCaptor.forClass(String.class);
        verify(messages).send(report.capture(), eq("5zqu88zsef83x8kj86igsqe1wa"));
        assertThat(report.getValue()).contains("연금복권720+ 당첨 확인");
    }
}
