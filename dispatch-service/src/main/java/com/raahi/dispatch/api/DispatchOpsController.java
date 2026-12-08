package com.raahi.dispatch.api;

import com.raahi.dispatch.repository.AssignmentRepository;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Operator view of cancellation incidents.
 *
 * <p>A cancellation that must not release a driver — because it is already
 * ACCEPTED or the ride is COMPLETED — records an incident instead of acting.
 * This endpoint is how those records stop being invisible. It is read-only: the
 * lifecycle is not modified through it, and reaching it requires a signed
 * request because {@code /ops/**} is behind the internal auth filter.</p>
 */
@RestController
@RequestMapping(path = "/ops/v1/dispatch", produces = MediaType.APPLICATION_JSON_VALUE)
public class DispatchOpsController {

    private final AssignmentRepository assignments;

    public DispatchOpsController(AssignmentRepository assignments) {
        this.assignments = assignments;
    }

    @GetMapping("/incidents")
    public Map<String, Object> incidents(
            @RequestParam(name = "limit", defaultValue = "50") int limit) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("incidents", assignments.listIncidents(Math.max(1, Math.min(limit, 200))));
        return body;
    }
}
