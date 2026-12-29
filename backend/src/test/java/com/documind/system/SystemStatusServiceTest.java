package com.documind.system;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.documind.system.SystemStatus.State;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class SystemStatusServiceTest {
    @Mock DatabaseCheck database;
    @Mock AiServiceClient aiService;
    @InjectMocks SystemStatusService service;

    @ParameterizedTest
    @CsvSource({"true,true,UP", "true,false,DEGRADED", "false,true,DOWN", "false,false,DOWN"})
    void derivesOverallState(boolean db, boolean ai, State expected) {
        when(database.isReady()).thenReturn(db);
        when(aiService.isReady()).thenReturn(ai);

        assertThat(service.current().status()).isEqualTo(expected);
    }
}
