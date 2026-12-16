package com.service.batch.api.lotto;

import com.service.batch.service.lotto.biz.LottoService;
import com.service.batch.config.InternalAuthFilter;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class LottoControllerTest {
    private final LottoService service = mock(LottoService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new LottoController(service))
            .addFilters(new InternalAuthFilter("test-internal")).build();

    @Test
    void routesPensionCheckAndReportsSuccess() throws Exception {
        mvc.perform(post("/lotto/api/pension/check").header("Auth-header", "test-internal"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUCCESS"));
        verify(service).checkPension();
        verifyNoMoreInteractions(service);
    }

    @Test
    void neverReturnsSuccessForFailedLookup() throws Exception {
        doThrow(new IllegalStateException("구매내역 조회 실패")).when(service).checkPension();
        mvc.perform(post("/lotto/api/pension/check").header("Auth-header", "test-internal"))
                .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.status").value("FAILED"));
    }

    @Test
    void requiresTheExistingInternalAuthentication() throws Exception {
        mvc.perform(post("/lotto/api/pension/check")).andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }

    @Test
    void missingConfigurationRejectsEvenAnEmptyHeader() throws Exception {
        MockMvcBuilders.standaloneSetup(new LottoController(service))
                .addFilters(new InternalAuthFilter("")).build()
                .perform(post("/lotto/api/pension/check").header("Auth-header", ""))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }
}
