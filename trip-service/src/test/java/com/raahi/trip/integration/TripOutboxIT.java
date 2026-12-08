package com.raahi.trip.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.raahi.trip.domain.GeoPoint;
import com.raahi.trip.messaging.EventCodec;
import com.raahi.trip.messaging.EventEnvelope;
import com.raahi.trip.messaging.EventTypes;
import com.raahi.trip.messaging.MessagingConfig;
import com.raahi.trip.messaging.MessagingProperties;
import com.raahi.trip.messaging.OutboxPublisher;
import com.raahi.trip.messaging.OutboxStore;
import com.raahi.trip.repository.TripRepository;
import com.raahi.trip.service.TripService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The Trip-outbox side of the workflow against real PostgreSQL and ElasticMQ.
 *
 * <p>Background scheduling is pushed far into the future so each test drives the
 * publisher and the queue explicitly: no assertion depends on thread timing.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "raahi.messaging.publisher-delay-ms=3600000",
        "raahi.messaging.consumer-delay-ms=3600000",
        "raahi.messaging.publisher-initial-delay-ms=3600000",
        "raahi.messaging.consumer-initial-delay-ms=3600000"})
class TripOutboxIT {

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TripRepository trips;

    @Autowired
    private OutboxStore outbox;

    @Autowired
    private OutboxPublisher publisher;

    @Autowired
    private OutboxStore outboxStore;

    @Autowired
    private EventCodec codec;

    @Autowired
    private MessagingProperties properties;

    @Autowired
    private SqsClient sqs;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private TransactionTemplate transactions;

    @Autowired
    private TripService tripService;

    private String dispatchQueueUrl;

    @BeforeEach
    void reset() {
        jdbc.update("DELETE FROM trip_inbox");
        jdbc.update("DELETE FROM trip_outbox");
        jdbc.update("DELETE FROM idempotency_keys");
        jdbc.update("DELETE FROM trips");
        dispatchQueueUrl = MessagingConfig.queueUrl(properties.getSqsEndpoint(), properties.getDispatchQueue());
        drain(dispatchQueueUrl);
    }

    private void drain(String queueUrl) {
        // PurgeQueue clears visible *and* in-flight messages in ElasticMQ, so a
        // message parked by the previous test cannot resurface mid-test.
        sqs.purgeQueue(software.amazon.awssdk.services.sqs.model.PurgeQueueRequest.builder()
                .queueUrl(queueUrl).build());
    }

    private List<Message> receive(String queueUrl, int max, int waitSeconds) {
        return sqs.receiveMessage(ReceiveMessageRequest.builder()
                .queueUrl(queueUrl)
                .maxNumberOfMessages(max)
                .waitTimeSeconds(waitSeconds)
                .visibilityTimeout(0)
                .build()).messages();
    }

    /**
     * Receives at most one message and hides it for long enough that it is not
     * received a second time in the same test. Using visibility 0 here would make
     * the same copy come back and trip the queue's redrive limit instead.
     */
    private List<Message> receiveOnce(String queueUrl) {
        return sqs.receiveMessage(ReceiveMessageRequest.builder()
                .queueUrl(queueUrl)
                .maxNumberOfMessages(1)
                .waitTimeSeconds(1)
                .visibilityTimeout(30)
                .build()).messages();
    }

    private static final String CORRELATION = "corr-outbox-0001";

    private UUID createTrip() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        // The request's correlation id is what the envelope must carry in M4.4C;
        // without an explicit value the service generates one, which this test
        // could not assert against.
        headers.set("X-Correlation-ID", CORRELATION);
        ResponseEntity<JsonNode> response = rest.exchange("/api/v1/trips", HttpMethod.POST,
                new HttpEntity<>("{\"riderId\":\"3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11\","
                        + "\"pickupLatitude\":25.080000,\"pickupLongitude\":55.140000,"
                        + "\"dropoffLatitude\":25.253174,\"dropoffLongitude\":55.365673}", headers),
                JsonNode.class);
        assertThat(response.getStatusCodeValue()).isEqualTo(201);
        return UUID.fromString(response.getBody().get("id").asText());
    }

    private int outboxCount(String status) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM trip_outbox WHERE status = ?", Integer.class, status);
        return count == null ? 0 : count;
    }

    @Test
    @DisplayName("A: the trip and exactly one TripRequested outbox row commit together")
    void tripAndOutboxCommitTogether() {
        UUID tripId = createTrip();

        assertThat(trips.findById(tripId)).isPresent();
        assertThat(outboxCount("PENDING")).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM trip_outbox WHERE aggregate_id = ?", Integer.class, tripId))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("A: a rolled-back transaction leaves neither the trip nor its outbox row")
    void rollbackLeavesNothing() {
        assertThatThrownBy(() -> transactions.execute(status -> {
            tripService.createTrip(UUID.randomUUID(),
                    new GeoPoint(new BigDecimal("25.080000"), new BigDecimal("55.140000")),
                    new GeoPoint(new BigDecimal("25.253174"), new BigDecimal("55.365673")),
                    null);
            throw new IllegalStateException("simulated failure after both writes");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trips", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trip_outbox", Integer.class)).isZero();
    }

    @Test
    @DisplayName("B: publishing sends the envelope to the dispatch queue and marks the row published")
    void publishesToDispatchQueue() {
        UUID tripId = createTrip();
        UUID eventId = jdbc.queryForObject(
                "SELECT event_id FROM trip_outbox WHERE aggregate_id = ?", UUID.class, tripId);

        publisher.publishPending();

        assertThat(outboxCount("PENDING")).isZero();
        assertThat(outboxCount("PUBLISHED")).isEqualTo(1);

        List<Message> messages = receive(dispatchQueueUrl, 10, 1);
        assertThat(messages).hasSize(1);

        EventEnvelope envelope = codec.decode(messages.get(0).body());
        assertThat(envelope.getEventType()).isEqualTo(EventTypes.TRIP_REQUESTED);
        assertThat(envelope.getEventId()).isEqualTo(eventId.toString());
        assertThat(envelope.getAggregateId()).isEqualTo(tripId.toString());
        assertThat(envelope.getCorrelationId()).isEqualTo(CORRELATION);
        assertThat(envelope.getPayload().get("tripId").asText()).isEqualTo(tripId.toString());
    }

    @Test
    @DisplayName("C: a crash after sending republishes the same event id; nothing is lost")
    void crashAfterSendRepublishesSameEvent() {
        UUID tripId = createTrip();
        UUID eventId = jdbc.queryForObject(
                "SELECT event_id FROM trip_outbox WHERE aggregate_id = ?", UUID.class, tripId);

        publisher.publishPending();
        List<Message> first = receiveOnce(dispatchQueueUrl);
        assertThat(first).hasSize(1);
        assertThat(codec.decode(first.get(0).body()).getEventId()).isEqualTo(eventId.toString());

        // Simulate the crash: the broker has the message but the row is still
        // marked pending (as if the process died before markPublished). The column
        // holds UTC timestamps and JdbcTemplate's session follows the JVM zone
        // (Asia/Karachi under surefire), so SQL now() must be converted explicitly —
        // a bare now() writes a timestamp five hours in the future and the claim
        // silently finds nothing.
        jdbc.update("UPDATE trip_outbox SET status = 'PENDING', published_at = NULL, "
                + "next_attempt_at = (now() AT TIME ZONE 'UTC') - interval '1 second' "
                + "WHERE event_id = ?", eventId);
        publisher.publishPending();

        List<Message> second = receiveOnce(dispatchQueueUrl);
        assertThat(second).hasSize(1);

        EventEnvelope duplicate = codec.decode(second.get(0).body());
        assertThat(duplicate.getEventId()).isEqualTo(eventId.toString());
        // The stored envelope is resent verbatim — same signature, same bytes — so a
        // consumer sees a duplicate it can deduplicate, not a new event.
        assertThat(second.get(0).body()).isEqualTo(first.get(0).body());
        assertThat(outboxCount("PUBLISHED")).isEqualTo(1);
        assertThat(receiveOnce(dispatchQueueUrl)).isEmpty();
    }

    @Test
    @DisplayName("K: concurrent publishers publish each event exactly once")
    void concurrentPublishersDoNotDuplicate() throws Exception {
        List<UUID> tripIds = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            tripIds.add(createTrip());
        }
        int publishers = 4;
        ExecutorService pool = Executors.newFixedThreadPool(publishers);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < publishers; i++) {
                futures.add(pool.submit(publisher::publishPending));
            }
            for (Future<?> future : futures) {
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }

        // SQS caps MaxNumberOfMessages at 10. Receive with a visibility timeout so
        // each batch is consumed once, and keep going until the queue is empty.
        List<Message> messages = new ArrayList<>();
        List<Message> batch;
        do {
            batch = sqs.receiveMessage(ReceiveMessageRequest.builder()
                    .queueUrl(dispatchQueueUrl).maxNumberOfMessages(10)
                    .waitTimeSeconds(1).visibilityTimeout(30).build()).messages();
            messages.addAll(batch);
        } while (!batch.isEmpty());
        Set<String> eventIds = new HashSet<>();
        for (Message message : messages) {
            EventEnvelope envelope = codec.decode(message.body());
            eventIds.add(envelope.getEventId());
        }

        assertThat(messages).hasSize(5);
        assertThat(eventIds).hasSize(5);
        assertThat(outboxCount("PUBLISHED")).isEqualTo(5);
        assertThat(outboxCount("PENDING")).isZero();
        assertThat(tripIds).hasSize(5);
    }
}
