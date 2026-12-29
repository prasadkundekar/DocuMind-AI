package com.documind.system;

import com.documind.system.SystemStatus.Components;
import com.documind.system.SystemStatus.State;
import org.springframework.stereotype.Service;

@Service
public class SystemStatusService {
    private final DatabaseCheck database;
    private final AiServiceClient aiService;

    SystemStatusService(DatabaseCheck database, AiServiceClient aiService) {
        this.database = database;
        this.aiService = aiService;
    }

    public SystemStatus current() {
        boolean db = database.isReady();
        boolean ai = aiService.isReady();
        State overall = !db ? State.DOWN : ai ? State.UP : State.DEGRADED;
        return new SystemStatus(overall, new Components(State.UP, state(db), state(ai)));
    }

    private static State state(boolean up) {
        return up ? State.UP : State.DOWN;
    }
}
