package com.raahi.payment.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.raahi.payment.messaging.EventCodec;
import com.raahi.payment.messaging.EventEnvelope;
import com.raahi.payment.messaging.EventTypes;
import com.raahi.payment.messaging.MessagingConfig;
import com.raahi.payment.messaging.MessagingProperties;
import com.raahi.payment.messaging.PaymentEventConsumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.GetQueueAttributesRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.PurgeQueueRequest;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A message the consumer cannot process must end up in the dead-letter queue.
 *
 * <p>The test queue carries {@code maxReceiveCount = 2} (declared in
 * {@code docker/elasticmq/elasticmq.conf}), so the assertion is not "the
 * consumer logged a warning": the broker itself must move the message after the
 * configured number of receives, and nothing may have been recorded as if the
 * event had been processed.</p>
 *
 * <p>Synchronisation is bounded polling on the queue attributes — there is no
 * fixed sleep and no assumption about how fast ElasticMQ redrives.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "raahi.messaging.consumer-delay-ms=3600000",
        "raahi.messaging.consumer-initial-delay-ms=3600000",
        "raahi.messaging.visibility-seconds=1"})
class PaymentDeadLetterIT extends AbstractPaymentIT {

    private static final long REDRIVE_DEADLINE_MS = 60_000L;

    @Autowired
    private SqsClient sqs;

    @Autowired
    private MessagingProperties messaging;

    @Autowired
    private EventCodec codec;

    @Autowired
    private PaymentEventConsumer consumer;

    @Autowired
    private ObjectMapper mapper;

    private String queueUrl;
    private String deadLetterUrl;

    @BeforeEach
    void resetQueues() {
        queueUrl = MessagingConfig.queueUrl(messaging.getSqsEndpoint(), messaging.getPaymentQueue());
        deadLetterUrl = queueUrl + "-dlq";
        sqs.purgeQueue(PurgeQueueRequest.builder().queueUrl(queueUrl).build());
        sqs.purgeQueue(PurgeQueueRequest.builder().queueUrl(deadLetterUrl).build());
    }

    private long total(String url) {
        String visible = sqs.getQueueAttributes(GetQueueAttributesRequest.builder()
                .queueUrl(url).attributeNamesWithStrings("ApproximateNumberOfMessages").build())
                .attributesAsStrings().get("ApproximateNumberOfMessages");
        String inflight = sqs.getQueueAttributes(GetQueueAttributesRequest.builder()
                .queueUrl(url).attributeNamesWithStrings("ApproximateNumberOfMessagesNotVisible").build())
                .attributesAsStrings().get("ApproximateNumberOfMessagesNotVisible");
        return Long.parseLong(visible) + Long.parseLong(inflight);
    }

    /** A well-formed envelope whose signed body no longer matches its signature. */
    private String poisonMessage(UUID tripId) {
        ObjectNode payload = mapper.createObjectNode();
        payload.put("tripId", tripId.toString());
        payload.put("riderId", "3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11");
        payload.put("currency", "AED");
        payload.put("fareAmount", "1000.00");
        payload.put("completedAt", Instant.now().toString());
        EventEnvelope envelope = codec.event(EventTypes.TRIP_COMPLETED, tripId, 5,
                null, null, payload, Instant.now());
        return codec.encode(envelope);
    }

    private int inboxRows() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM payment_event_inbox", Integer.class);
        return count == null ? 0 : count;
    }

    @Test
    @DisplayName("a poison message is redriven to the DLQ after maxReceiveCount, not acknowledged")
    void poisonMessageReachesDeadLetterQueue() {
        UUID tripId = UUID.randomUUID();
        String poison = poisonMessage(tripId)
                .replace("\"fareAmount\":\"1000.00\"", "\"fareAmount\":\"9999.00\"");
        sqs.sendMessage(SendMessageRequest.builder().queueUrl(queueUrl).messageBody(poison).build());

        long deadline = System.currentTimeMillis() + REDRIVE_DEADLINE_MS;
        while (System.currentTimeMillis() < deadline && total(deadLetterUrl) < 1) {
            consumer.poll();
        }

        assertThat(total(deadLetterUrl))
                .as("the broker must move the message to %s after maxReceiveCount", deadLetterUrl)
                .isGreaterThanOrEqualTo(1);

        // Nothing was recorded as if the event had been applied.
        assertThat(inboxRows()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payments WHERE trip_id = ?",
                Integer.class, tripId)).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_trip_cancellations WHERE trip_id = ?",
                Integer.class, tripId)).isZero();

        // The dead lettered message is the one we sent, byte for byte.
        List<Message> dead = sqs.receiveMessage(ReceiveMessageRequest.builder()
                .queueUrl(deadLetterUrl).maxNumberOfMessages(1).waitTimeSeconds(2)
                .visibilityTimeout(1).build()).messages();
        assertThat(dead).hasSize(1);
        assertThat(dead.get(0).body()).isEqualTo(poison);
        sqs.deleteMessage(DeleteMessageRequest.builder()
                .queueUrl(deadLetterUrl).receiptHandle(dead.get(0).receiptHandle()).build());

        // And it is no longer cycling on the main queue.
        assertThat(total(queueUrl)).isZero();
    }
}
