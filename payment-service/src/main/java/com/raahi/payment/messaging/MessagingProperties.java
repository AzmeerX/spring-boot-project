package com.raahi.payment.messaging;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "raahi.messaging")
public class MessagingProperties {

    /** Shared HMAC secret; validated to at least 32 characters at startup. */
    private String hmacSecret = "";

    private String sqsEndpoint = "http://localhost:9324";
    private String dispatchQueue = "raahi-dispatch-commands";
    private String tripQueue = "raahi-trip-events";

    /** Destination for TripCompleted: the Payment Service's queue. */
    private String paymentQueue = "raahi-payment-commands";

    /** Messaging can be disabled for unit tests that do not need a broker. */
    private boolean enabled = true;

    private int publisherBatchSize = 20;
    private long publisherDelayMs = 500;
    private long consumerDelayMs = 500;
    private int consumerMaxMessages = 10;
    private int visibilitySeconds = 30;

    /** Long-poll window; 1 keeps the loop responsive without busy-waiting. */
    private int consumerWaitSeconds = 1;
    /** Lease taken while an outbox row is being sent. */
    private int sendLeaseSeconds = 30;
    /** Attempts before an outbox row keeps its last error and waits a full backoff. */
    private int maxSendAttempts = 10;

    public String getHmacSecret() {
        return hmacSecret;
    }

    public void setHmacSecret(String hmacSecret) {
        this.hmacSecret = hmacSecret;
    }

    public String getSqsEndpoint() {
        return sqsEndpoint;
    }

    public void setSqsEndpoint(String sqsEndpoint) {
        this.sqsEndpoint = sqsEndpoint;
    }

    public String getDispatchQueue() {
        return dispatchQueue;
    }

    public void setDispatchQueue(String dispatchQueue) {
        this.dispatchQueue = dispatchQueue;
    }

    public String getTripQueue() {
        return tripQueue;
    }

    public void setTripQueue(String tripQueue) {
        this.tripQueue = tripQueue;
    }

    public String getPaymentQueue() {
        return paymentQueue;
    }

    public void setPaymentQueue(String paymentQueue) {
        this.paymentQueue = paymentQueue;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getPublisherBatchSize() {
        return publisherBatchSize;
    }

    public void setPublisherBatchSize(int publisherBatchSize) {
        this.publisherBatchSize = publisherBatchSize;
    }

    public long getPublisherDelayMs() {
        return publisherDelayMs;
    }

    public void setPublisherDelayMs(long publisherDelayMs) {
        this.publisherDelayMs = publisherDelayMs;
    }

    public long getConsumerDelayMs() {
        return consumerDelayMs;
    }

    public void setConsumerDelayMs(long consumerDelayMs) {
        this.consumerDelayMs = consumerDelayMs;
    }

    public int getConsumerMaxMessages() {
        return consumerMaxMessages;
    }

    public void setConsumerMaxMessages(int consumerMaxMessages) {
        this.consumerMaxMessages = consumerMaxMessages;
    }

    public int getVisibilitySeconds() {
        return visibilitySeconds;
    }

    public void setVisibilitySeconds(int visibilitySeconds) {
        this.visibilitySeconds = visibilitySeconds;
    }

    public int getConsumerWaitSeconds() {
        return consumerWaitSeconds;
    }

    public void setConsumerWaitSeconds(int consumerWaitSeconds) {
        this.consumerWaitSeconds = consumerWaitSeconds;
    }

    public int getSendLeaseSeconds() {
        return sendLeaseSeconds;
    }

    public void setSendLeaseSeconds(int sendLeaseSeconds) {
        this.sendLeaseSeconds = sendLeaseSeconds;
    }

    public int getMaxSendAttempts() {
        return maxSendAttempts;
    }

    public void setMaxSendAttempts(int maxSendAttempts) {
        this.maxSendAttempts = maxSendAttempts;
    }
}
