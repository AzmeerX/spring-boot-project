package com.raahi.payment.ops;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Operator surface.
 *
 * <p>Everything here is behind the internal signature filter ({@code /ops/**}),
 * read-only unless it is an explicit, audited action, and none of it can touch
 * ledger entries: there is no endpoint that posts journals, and captured money is
 * only ever referred to the refund workflow.</p>
 *
 * <p>{@code X-Raahi-Actor} is required on actions. It is recorded in
 * {@code ops_audit} so "who ran this" is answerable after the fact.</p>
 */
@RestController
@RequestMapping(path = "/ops/v1", produces = MediaType.APPLICATION_JSON_VALUE)
public class OpsController {

    private final PaymentOpsService paymentOps;
    private final DlqAdmin dlqAdmin;
    private final OpsAudit audit;

    public OpsController(PaymentOpsService paymentOps, DlqAdmin dlqAdmin, OpsAudit audit) {
        this.paymentOps = paymentOps;
        this.dlqAdmin = dlqAdmin;
        this.audit = audit;
    }

    // ------------------------------------------------------------- payment view

    @GetMapping("/payments/conflicts")
    public Map<String, Object> conflicts() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("unresolved", paymentOps.unresolvedCount());
        body.put("conflicts", paymentOps.unresolvedConflicts());
        return body;
    }

    @PostMapping(path = "/payments/{paymentId}/reconcile",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> reconcile(
            @PathVariable("paymentId") UUID paymentId,
            @RequestHeader(value = "X-Raahi-Actor", required = false) String actor) {
        return ResponseEntity.ok(paymentOps.reconcile(paymentId, requireActor(actor)));
    }

    @PostMapping(path = "/payments/{paymentId}/resolution",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> resolve(
            @PathVariable("paymentId") UUID paymentId,
            @RequestHeader(value = "X-Raahi-Actor", required = false) String actor,
            @RequestBody Map<String, String> body) {
        String resolution = body.get("resolution");
        if (resolution == null || resolution.trim().isEmpty()) {
            return ResponseEntity.badRequest().build();
        }
        return ResponseEntity.ok(
                paymentOps.resolveExternally(paymentId, requireActor(actor), resolution,
                        body.get("note")));
    }

    // --------------------------------------------------------------------- DLQ

    @GetMapping("/messaging/dlq")
    public Map<String, Object> dlq(@RequestParam(name = "max", defaultValue = "10") int max) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("messages", dlqAdmin.inspect(max));
        return body;
    }

    @PostMapping("/messaging/dlq/replay")
    public Map<String, Object> replayDlq(
            @RequestParam(name = "max", defaultValue = "10") int max,
            @RequestHeader(value = "X-Raahi-Actor", required = false) String actor) {
        return dlqAdmin.replay(max, requireActor(actor));
    }

    // ------------------------------------------------------------------- audit

    @GetMapping("/audit")
    public Map<String, Object> auditTrail(@RequestParam(name = "limit", defaultValue = "50") int limit) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("actions", audit.recent(Math.max(1, Math.min(limit, 200))));
        return body;
    }

    private String requireActor(String actor) {
        if (actor == null || actor.trim().isEmpty()) {
            throw new PaymentOpsService.OpsConflictException("ACTOR_REQUIRED",
                    "X-Raahi-Actor is required on operator actions");
        }
        return actor.trim();
    }
}
