package com.raahi.payment.ops;

import com.raahi.payment.messaging.EventCodec;
import com.raahi.payment.messaging.EventEnvelope;
import com.raahi.payment.messaging.MessagingConfig;
import com.raahi.payment.messaging.MessagingProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageSystemAttributeName;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Controlled inspection and replay of dead-lettered messages.
 *
 * <p>A replay never re-serialises the event: the exact bytes that were dead
 * lettered are republished, which preserves the event id, correlation id,
 * schema version and signature by construction. Before republishing, the body is
 * decoded — and decoding verifies the HMAC — so a tampered message cannot be
 * pushed back into the system by an operator.</p>
 *
 * <p>Loop protection is the audit trail: a message id that was already replayed
 * once is left in the DLQ and reported as quarantined, rather than being cycled
 * forever. Batches are bounded, and the DLQ copy is deleted only after the
 * publish succeeded.</p>
 */
@Service
public class DlqAdmin {

    private static final Logger log = LoggerFactory.getLogger(DlqAdmin.class);

    /** Only this service's own queue may be inspected; no arbitrary queue names. */
    private static final int MAX_BATCH = 20;

    private final SqsClient sqs;
    private final MessagingProperties properties;
    private final EventCodec codec;
    private final OpsAudit audit;

    public DlqAdmin(SqsClient sqs, MessagingProperties properties, EventCodec codec, OpsAudit audit) {
        this.sqs = sqs;
        this.properties = properties;
        this.codec = codec;
        this.audit = audit;
    }

    private String sourceQueueUrl() {
        return MessagingConfig.queueUrl(properties.getSqsEndpoint(), properties.getPaymentQueue());
    }

    private String deadLetterQueueUrl() {
        return sourceQueueUrl() + "-dlq";
    }

    /** Read-only: peeks at the DLQ without acknowledging anything. */
    public List<Map<String, Object>> inspect(int max) {
        int batch = Math.max(1, Math.min(max, MAX_BATCH));
        List<Message> messages = sqs.receiveMessage(ReceiveMessageRequest.builder()
                .queueUrl(deadLetterQueueUrl())
                .maxNumberOfMessages(batch)
                .waitTimeSeconds(1)
                // Zero visibility: a peek must not hide the message from the replay an
                // operator performs seconds later. Nothing is acknowledged here.
                .visibilityTimeout(0)
                .messageSystemAttributeNames(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT)
                .build()).messages();

        List<Map<String, Object>> out = new ArrayList<>();
        for (Message message : messages) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("messageId", message.messageId());
            row.put("receiveCount", message.attributes()
                    .getOrDefault(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT, "1"));
            row.put("bodyBytes", message.body() == null ? 0 : message.body().length());
            row.put("bodySha256Prefix", sha256Prefix(message.body()));
            row.put("alreadyReplayed", audit.wasReplayed(message.messageId()));
            try {
                EventEnvelope envelope = codec.decode(message.body());
                row.put("signatureValid", true);
                row.put("eventType", envelope.getEventType());
                row.put("eventId", envelope.getEventId());
                row.put("correlationId", envelope.getCorrelationId());
                row.put("schemaVersion", envelope.getSchemaVersion());
            } catch (RuntimeException e) {
                // The reason it is dead: reported, never hidden.
                row.put("signatureValid", false);
                row.put("failure", e.getMessage());
            }
            out.add(row);
        }
        return out;
    }

    /**
     * Republishes up to {@code max} valid messages to the source queue.
     *
     * @return per-message outcomes, including the ones deliberately left behind
     */
    public Map<String, Object> replay(int max, String actor) {
        int batch = Math.max(1, Math.min(max, MAX_BATCH));
        List<Message> messages = sqs.receiveMessage(ReceiveMessageRequest.builder()
                .queueUrl(deadLetterQueueUrl())
                .maxNumberOfMessages(batch)
                .waitTimeSeconds(1)
                .visibilityTimeout(30)
                .build()).messages();

        List<Map<String, Object>> results = new ArrayList<>();
        int replayed = 0;
        int quarantined = 0;
        int skipped = 0;

        for (Message message : messages) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("messageId", message.messageId());

            EventEnvelope envelope;
            try {
                envelope = codec.decode(message.body());
            } catch (RuntimeException e) {
                // Left in the DLQ: an unsigned or malformed body must not be
                // republished, and deleting it would destroy the evidence.
                row.put("outcome", "SKIPPED_INVALID_SIGNATURE");
                row.put("failure", e.getMessage());
                skipped++;
                audit.record(actor, "DLQ_REPLAY_SKIPPED", message.messageId(),
                        "INVALID_SIGNATURE", e.getMessage());
                results.add(row);
                continue;
            }

            if (audit.wasReplayed(message.messageId())) {
                // Already sent back once and dead lettered again: stop cycling.
                row.put("outcome", "QUARANTINED_REPEAT");
                row.put("eventId", envelope.getEventId());
                quarantined++;
                audit.record(actor, "DLQ_QUARANTINE", message.messageId(), "REPEAT",
                        "message was replayed before and returned to the DLQ; left in place");
                results.add(row);
                continue;
            }

            // Same bytes: eventId, correlationId, schemaVersion and signature survive.
            sqs.sendMessage(SendMessageRequest.builder()
                    .queueUrl(sourceQueueUrl())
                    .messageBody(message.body())
                    .build());

            // Deleted only after a successful publish.
            sqs.deleteMessage(DeleteMessageRequest.builder()
                    .queueUrl(deadLetterQueueUrl())
                    .receiptHandle(message.receiptHandle())
                    .build());

            row.put("outcome", "REPLAYED");
            row.put("eventId", envelope.getEventId());
            row.put("correlationId", envelope.getCorrelationId());
            row.put("schemaVersion", envelope.getSchemaVersion());
            replayed++;
            audit.record(actor, "DLQ_REPLAY", message.messageId(), "REPLAYED",
                    "eventId=" + envelope.getEventId() + " type=" + envelope.getEventType());
            results.add(row);
        }

        log.info("dlq_replay actor={} replayed={} quarantined={} skipped={}",
                actor, replayed, quarantined, skipped);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("queue", properties.getPaymentQueue());
        summary.put("replayed", replayed);
        summary.put("quarantined", quarantined);
        summary.put("skipped", skipped);
        summary.put("messages", results);
        return summary;
    }

    private static String sha256Prefix(String body) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(body == null
                    ? new byte[0] : body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) {
                sb.append(String.format("%02x", hash[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return "unavailable";
        }
    }
}
