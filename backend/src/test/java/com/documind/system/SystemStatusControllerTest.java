package com.documind.system;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.documind.system.SystemStatus.Components;
import com.documind.system.SystemStatus.State;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(SystemStatusController.class)
class SystemStatusControllerTest {
    @Autowired MockMvc mvc;
    @MockitoBean SystemStatusService service;

    @Test
    void returnsComponentStates() throws Exception {
        when(service.current()).thenReturn(
                new SystemStatus(State.DEGRADED, new Components(State.UP, State.UP, State.DOWN)));

        mvc.perform(get("/api/v1/system/status"))
                .andExpect(status().isOk())
                .andExpect(header().exists("X-Request-ID"))
                .andExpect(jsonPath("$.status").value("DEGRADED"))
                .andExpect(jsonPath("$.components.aiService").value("DOWN"));
    }

    @Test
    void hidesInternalErrorDetails() throws Exception {
        when(service.current()).thenThrow(new IllegalStateException("secret detail"));

        mvc.perform(get("/api/v1/system/status"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.detail").value("An unexpected error occurred."));
    }
}
