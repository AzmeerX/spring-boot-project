package com.raahi.dispatch.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.raahi.dispatch.domain.Assignment;
import com.raahi.dispatch.domain.Driver;
import com.raahi.dispatch.domain.DriverStatus;
import com.raahi.dispatch.domain.GeoPoint;
import com.raahi.dispatch.domain.Vehicle;
import com.raahi.dispatch.messaging.DispatchEventConsumer;
import com.raahi.dispatch.messaging.EventCodec;
import com.raahi.dispatch.messaging.EventEnvelope;
import com.raahi.dispatch.messaging.EventTypes;
import com.raahi.dispatch.messaging.MessagingConfig;
import com.raahi.dispatch.messaging.MessagingProperties;
import com.raahi.dispatch.repository.AssignmentRepository;
import com.raahi.dispatch.repository.DriverRepository;
import com.raahi.dispatch.repository.OutboxMessage;
import com.raahi.dispatch.repository.ReservationOutcome;
import com.raahi.dispatch.service.DriverService;
import com.raahi.dispatch.service.DispatchService;
import com.raahi.dispatch.service.DispatchWorkflowOutcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.GetQueueAttributesRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Dispatch consumer against real DynamoDB Local and ElasticMQ.
 *
 * <p>Everything asserted here is persisted state: the driver item, the
 * assignment, the inbox record and the outbox record. A duplicate command must
 * leave all four unchanged; a failed transaction must leave none of them.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "raahi.messaging.consumer-delay-ms=3600000",
        "raahi.messaging.relay-delay-ms=3600000",
        "raahi.messaging.consumer-initial-delay-ms=3600000",
        "raahi.messaging.relay-initial-delay-ms=3600000",
        "raahi.messaging.visibility-seconds=1"})
class DispatchEventConsumerIT extends AbstractDispatchIT {

    private static final double LAT = 25.08;
    private static final double LON = 55.14;

    @Autowired
    private DriverService driverService;

    @Autowired
    private DriverRepository drivers;

    @Autowired
    private AssignmentRepository assignments;

    @Autowired
    private DispatchEventConsumer consumer;

    @Autowired
    private DispatchService dispatch;

    @Autowired
    private EventCodec codec;

    @Autowired
    private MessagingProperties messaging;

    @Autowired
    private SqsClient sqs;

    @Autowired
    private ObjectMapper mapper;

    private String commandQueue;

    @BeforeEach
    void reset() {
        DynamoDbTestSupport.clearTable(dynamoDbClient,
                properties.getDynamoDb().getOutboxTable(), "eventId");
        DynamoDbTestSupport.clearTable(dynamoDbClient,
                properties.getDynamoDb().getInboxTable(), "eventId");
        commandQueue = MessagingConfig.queueUrl(messaging.getSqsEndpoint(), messaging.getDispatchQueue());
        drain(commandQueue);
        drain(commandQueue + "-dlq");
    }

    private void drain(String queueUrl) {
        // PurgeQueue clears visible *and* in-flight messages in ElasticMQ, so a
        // command the previous test left unacknowledged cannot resurface mid-test.
        sqs.purgeQueue(software.amazon.awssdk.services.sqs.model.PurgeQueueRequest.builder()
                .queueUrl(queueUrl).build());
    }

    private UUID registerDriver() {
        Driver driver = driverService.register(null, "Ayesha Khan",
                new Vehicle(Vehicle.Type.SEDAN, "Toyota Camry", "DXB-" + UUID.randomUUID().toString().substring(0, 5), "White"),
                DriverStatus.AVAILABLE, new GeoPoint(BigDecimal.valueOf(LAT), BigDecimal.valueOf(LON)));
        return driver.getDriverId();
    }

    private String tripRequested(UUID tripId) {
        return tripRequested(tripId, tripId.toString());
    }

    private String tripRequested(UUID tripId, String correlationId) {
        ObjectNode payload = mapper.createObjectNode();
        payload.put("tripId", tripId.toString());
        payload.put("riderId", UUID.randomUUID().toString());
        payload.put("pickupLatitude", LAT);
        payload.put("pickupLongitude", LON);
        payload.put("fareAmount", new BigDecimal("42.50"));
        payload.put("currency", "AED");
        payload.put("requestedAt", Instant.now().toString());
        EventEnvelope envelope = codec.event(EventTypes.TRIP_REQUESTED, tripId, 1,
                correlationId, null, payload, Instant.now());
        return codec.encode(envelope);
    }

    private void send(String body) {
        sqs.sendMessage(SendMessageRequest.builder().queueUrl(commandQueue).messageBody(body).build());
    }

    private long outboxCount() {
        return dynamoDbClient.scan(ScanRequest.builder()
                .tableName(properties.getDynamoDb().getOutboxTable()).build()).count();
    }

    private List<Map<String, AttributeValue>> outboxItems() {
        return dynamoDbClient.scan(ScanRequest.builder()
                .tableName(properties.getDynamoDb().getOutboxTable()).build()).items();
    }

    private String outboxType() {
        List<Map<String, AttributeValue>> items = outboxItems();
        return items.isEmpty() ? null : items.get(0).get("eventType").s();
    }

    private long inboxCount() {
        return dynamoDbClient.scan(ScanRequest.builder()
                .tableName(properties.getDynamoDb().getInboxTable()).build()).count();
    }

    private long queueAttribute(String queueUrl, String attribute) {
        // attributesAsStrings(): attributes() is keyed by the QueueAttributeName
        // enum, so a String lookup silently returns null and every counter reads 0.
        String value = sqs.getQueueAttributes(GetQueueAttributesRequest.builder()
                .queueUrl(queueUrl).attributeNamesWithStrings(attribute).build())
                .attributesAsStrings().get(attribute);
        return value == null ? 0 : Long.parseLong(value);
    }

    private List<Message> receiveFor(String queueUrl, int max, int waitSeconds, int visibilitySeconds) {
        return sqs.receiveMessage(ReceiveMessageRequest.builder()
                .queueUrl(queueUrl)
                .maxNumberOfMessages(max)
                .waitTimeSeconds(waitSeconds)
                .visibilityTimeout(visibilitySeconds)
                .build()).messages();
    }

    /** Bounded wait for a redelivery: poll with a deadline, never a fixed sleep. */
    private void awaitVisible(String queueUrl, long atLeast, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (queueAttribute(queueUrl, "ApproximateNumberOfMessages") >= atLeast) {
                return;
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting for redelivery", interrupted);
            }
        }
        throw new AssertionError("no message became visible on " + queueUrl + " within " + timeoutMs + " ms");
    }

    @Test
    @DisplayName("N: duplicate deliveries keep the same correlation id and are logged as duplicates")
    void duplicateDeliveryKeepsCorrelation() {
        registerDriver();
        UUID tripId = UUID.randomUUID();
        String correlation = "corr-dup-0002";
        String body = tripRequested(tripId, correlation);
        send(body);
        send(body);

        ch.qos.logback.classic.Logger consumerLogger = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(DispatchEventConsumer.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        consumerLogger.addAppender(appender);
        try {
            consumer.poll();
        } finally {
            consumerLogger.detachAppender(appender);
        }

        long correlated = appender.list.stream()
                .filter(e -> correlation.equals(e.getMDCPropertyMap().get("correlationId")))
                .count();
        assertThat(correlated).as("both deliveries logged under the same correlation id").isEqualTo(2);
        assertThat(outboxCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("M: DriverAssigned carries the request's correlation id and names TripRequested as cause")
    void correlationPropagatesIntoDriverAssigned() {
        registerDriver();
        UUID tripId = UUID.randomUUID();
        String correlation = "corr-dispatch-0001";
        send(tripRequested(tripId, correlation));

        consumer.poll();

        assertThat(outboxCount()).isEqualTo(1);
        Map<String, AttributeValue> item = outboxItems().get(0);
        EventEnvelope emitted = codec.decode(item.get("envelope").s());
        assertThat(emitted.getEventType()).isEqualTo(EventTypes.DRIVER_ASSIGNED);
        assertThat(emitted.getCorrelationId()).isEqualTo(correlation);
        assertThat(emitted.getCausationId()).isNotBlank();
        assertThat(UUID.fromString(emitted.getCausationId())).isNotNull();
    }

    @Test
    @DisplayName("D: the same TripRequested twice reserves one driver and records one DriverAssigned")
    void duplicateCommandReservesOnce() {
        UUID driverId = registerDriver();
        UUID tripId = UUID.randomUUID();
        String body = tripRequested(tripId);
        send(body);
        send(body);

        consumer.poll();

        Assignment assignment = assignments.findByTripId(tripId).orElseThrow(AssertionError::new);
        assertThat(assignment.getDriverId()).isEqualTo(driverId);
        Driver driver = drivers.findById(driverId).orElseThrow(AssertionError::new);
        assertThat(driver.getStatus()).isEqualTo(DriverStatus.RESERVED);
        assertThat(driver.getActiveTripId()).isEqualTo(tripId);
        assertThat(inboxCount()).isEqualTo(1);
        assertThat(outboxCount()).isEqualTo(1);
        assertThat(outboxType()).isEqualTo(EventTypes.DRIVER_ASSIGNED);
        assertThat(queueAttribute(commandQueue, "ApproximateNumberOfMessages")).isZero();
    }

    @Test
    @DisplayName("E: a reservation transaction that fails writes none of the four records")
    void failedTransactionWritesNothing() {
        UUID driverId = registerDriver();
        UUID tripId = UUID.randomUUID();
        send(tripRequested(tripId));
        consumer.poll();

        Driver reserved = drivers.findById(driverId).orElseThrow(AssertionError::new);
        long revision = reserved.getRevision();

        // Same driver, same slot, new attempt: the driver condition must fail
        // because it is already reserved, and nothing of this attempt may land.
        Assignment second = Assignment.assigned(UUID.randomUUID(), driverId,
                "fingerprint-2", GeoPoint.of(LAT, LON), BigDecimal.valueOf(5), Instant.now());
        Driver stale = reserved.copy();
        ReservationOutcome outcome = assignments.tryReserve(second, stale,
                UUID.randomUUID().toString(),
                new OutboxMessage(UUID.randomUUID(), EventTypes.DRIVER_ASSIGNED,
                        second.getTripId(), "{}", Instant.now()));

        assertThat(outcome).isEqualTo(ReservationOutcome.DRIVER_TAKEN);
        assertThat(assignments.findByTripId(second.getTripId())).isEmpty();
        assertThat(inboxCount()).isEqualTo(1);
        assertThat(outboxCount()).isEqualTo(1);
        assertThat(drivers.findById(driverId).orElseThrow(AssertionError::new).getRevision())
                .isEqualTo(revision);
    }

    @Test
    @DisplayName("F: with no eligible driver, DispatchUnavailable and the inbox are recorded atomically")
    void noDriverRecordsUnavailable() {
        UUID tripId = UUID.randomUUID();
        send(tripRequested(tripId));

        consumer.poll();

        assertThat(assignments.findByTripId(tripId)).isEmpty();
        assertThat(inboxCount()).isEqualTo(1);
        assertThat(outboxCount()).isEqualTo(1);
        assertThat(outboxType()).isEqualTo(EventTypes.DISPATCH_UNAVAILABLE);
        assertThat(dynamoDbClient.scan(ScanRequest.builder()
                .tableName(properties.getDynamoDb().getDriversTable()).build()).count()).isZero();
    }

    @Test
    @DisplayName("K: two trips competing for one driver: one assignment, one unavailable")
    void twoTripsOneDriver() {
        registerDriver();
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        send(tripRequested(first));
        send(tripRequested(second));

        consumer.poll();

        boolean firstAssigned = assignments.findByTripId(first).isPresent();
        boolean secondAssigned = assignments.findByTripId(second).isPresent();
        assertThat(firstAssigned ^ secondAssigned).isTrue();
        assertThat(inboxCount()).isEqualTo(2);
        assertThat(outboxCount()).isEqualTo(2);

        List<String> types = outboxItems().stream()
                .map(item -> item.get("eventType").s())
                .sorted()
                .collect(java.util.stream.Collectors.toList());
        assertThat(types).containsExactlyInAnyOrder(EventTypes.DISPATCH_UNAVAILABLE, EventTypes.DRIVER_ASSIGNED);
    }

    @Test
    @DisplayName("I: an unsigned command is never acknowledged and never assigns a driver")
    void invalidSignatureLeavesMessageOnQueue() {
        registerDriver();
        UUID tripId = UUID.randomUUID();
        String tampered = tripRequested(tripId)
                .replace("\"currency\":\"AED\"", "\"currency\":\"USD\"");
        send(tampered);

        consumer.poll();

        assertThat(assignments.findByTripId(tripId)).isEmpty();
        assertThat(inboxCount()).isZero();
        // Not acknowledged: still on the queue, in flight or visible again.
        assertThat(queueAttribute(commandQueue, "ApproximateNumberOfMessages")
                + queueAttribute(commandQueue, "ApproximateNumberOfMessagesNotVisible"))
                .isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("L: a committed dispatch whose DeleteMessage never happened is absorbed on redelivery")
    void commitBeforeDeleteIsAbsorbedByRedelivery() {
        UUID driverId = registerDriver();
        UUID tripId = UUID.randomUUID();
        send(tripRequested(tripId));

        // Emulate the consumer's receive, then run the real business call and stop
        // before deleting: the transaction is committed, the message is not.
        List<Message> received = receiveFor(commandQueue, 1, 0, 1);
        assertThat(received).hasSize(1);
        EventEnvelope envelope = codec.decode(received.get(0).body());

        DispatchWorkflowOutcome outcome = dispatch.assignForEvent(tripId,
                new GeoPoint(BigDecimal.valueOf(LAT), BigDecimal.valueOf(LON)),
                null, envelope.getEventId(), envelope.getCorrelationId(), envelope.getOccurredAt());
        assertThat(outcome).isEqualTo(DispatchWorkflowOutcome.ASSIGNED);

        assertThat(inboxCount()).isEqualTo(1);
        assertThat(outboxCount()).isEqualTo(1);

        awaitVisible(commandQueue, 1, 10_000L);
        consumer.poll();

        // Redelivery hits the inbox: acknowledged, and nothing applied twice.
        assertThat(assignments.findByTripId(tripId).orElseThrow(AssertionError::new).getDriverId())
                .isEqualTo(driverId);
        assertThat(inboxCount()).isEqualTo(1);
        assertThat(outboxCount()).isEqualTo(1);
        assertThat(queueAttribute(commandQueue, "ApproximateNumberOfMessages")).isZero();
    }
}
