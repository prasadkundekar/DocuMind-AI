package com.documind.system;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/system")
class SystemStatusController {
    private final SystemStatusService service;

    SystemStatusController(SystemStatusService service) {
        this.service = service;
    }

    /** Always 200: the body describes component health, so the UI can show partial failure. */
    @GetMapping("/status")
    SystemStatus status() {
        return service.current();
    }
}
