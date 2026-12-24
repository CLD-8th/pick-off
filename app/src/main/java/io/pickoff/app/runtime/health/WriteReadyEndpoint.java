package io.pickoff.app.runtime.health;

import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse;
import org.springframework.boot.actuate.endpoint.web.annotation.WebEndpoint;
import org.springframework.stereotype.Component;

@Component
@WebEndpoint(id = "writeready")
public class WriteReadyEndpoint {
    private final WriteReadyService service;

    public WriteReadyEndpoint(WriteReadyService service) {
        this.service = service;
    }

    @ReadOperation
    public WebEndpointResponse<WriteReadyService.Report> read() {
        var report = service.check();
        int status = report.status() == WriteReadyService.Status.UP
                ? WebEndpointResponse.STATUS_OK : WebEndpointResponse.STATUS_SERVICE_UNAVAILABLE;
        return new WebEndpointResponse<>(report, status);
    }
}
