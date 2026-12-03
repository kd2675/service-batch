package com.service.batch.api.batch.act;

import com.service.batch.api.batch.biz.BatchApiService;
import com.service.batch.api.batch.dispatch.BatchDispatch;
import com.service.batch.api.batch.dispatch.BatchDispatchStore.Kind;
import com.service.batch.api.batch.dispatch.BatchDispatchStore.Run;
import com.service.batch.api.batch.dispatch.BatchDispatchStore.State;
import org.example.core.request.BatchExecuteRequest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class BatchApiControllerTest {
    private final BatchApiService service = mock(BatchApiService.class);
    private static final String API = "/service/batch/api/gateway";

    @Test
    void distinguishesFailedExecutionOverloadAndMalformedInput() throws Exception {
        MockMvc mvc = mvc(new StaticListableBeanFactory());
        when(service.execute(any())).thenThrow(new IllegalStateException("Spring Batch FAILED"));
        when(service.executeAsync(any())).thenThrow(new RejectedExecutionException());

        mvc.perform(post(API + "/execute").contentType(MediaType.APPLICATION_JSON).content("{\"jobType\":\"x\"}"))
                .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.success").value(false));
        mvc.perform(post(API + "/executeAsync").contentType(MediaType.APPLICATION_JSON).content("{\"jobType\":\"x\"}"))
                .andExpect(status().isServiceUnavailable()).andExpect(header().string("Retry-After", "5"));
        mvc.perform(post(API + "/executeAsync").contentType(MediaType.APPLICATION_JSON).content("{"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void durableRequestReturnsItsIdAndCanBeQueriedWithoutExposingPayload() throws Exception {
        BatchDispatch dispatch = mock(BatchDispatch.class);
        StaticListableBeanFactory factory = new StaticListableBeanFactory();
        factory.addBean("batchDispatch", dispatch);
        MockMvc mvc = mvc(factory);
        Run run = new Run("id-123", Kind.JOB, "x", "{\"private\":true}", State.QUEUED, LocalDateTime.now(), null, null);
        when(dispatch.enqueue(any(BatchExecuteRequest.class))).thenReturn(run);
        when(dispatch.status("id-123")).thenReturn(Optional.of(run));

        mvc.perform(post(API + "/executeAsync").contentType(MediaType.APPLICATION_JSON).content("{\"jobType\":\"x\"}"))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.requestId").value("id-123"))
                .andExpect(jsonPath("$.status").value("QUEUED"));
        mvc.perform(get(API + "/status/id-123")).andExpect(status().isOk())
                .andExpect(jsonPath("$.payload").doesNotExist());
        verify(service, never()).executeAsync(any());
    }

    private MockMvc mvc(StaticListableBeanFactory factory) {
        return MockMvcBuilders.standaloneSetup(new BatchApiController(service, factory.getBeanProvider(BatchDispatch.class))).build();
    }
}
