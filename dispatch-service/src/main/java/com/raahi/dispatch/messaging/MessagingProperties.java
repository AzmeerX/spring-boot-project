package com.raahi.dispatch.messaging;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "raahi.messaging")
public class MessagingProperties {

    private String hmacSecret = "";
    private String sqsEndpoint = "http://localhost:9324";
    private String dispatchQueue = "raahi-dispatch-commands";
    private String tripQueue = "raahi-trip-events";
    private boolean enabled = true;

    private int consumerMaxMessages = 10;
    private int consumerMaxBatchesPerPoll = 10;
    private int visibilitySeconds = 30;
    private long consumerDelayMs = 500;
    private long relayDelayMs = 500;
    private int relayBatchSize = 20;
    private int relayLeaseSeconds = 30;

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

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getConsumerMaxMessages() {
        return consumerMaxMessages;
    }

    public int getConsumerMaxBatchesPerPoll() {
        return consumerMaxBatchesPerPoll;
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

    public long getConsumerDelayMs() {
        return consumerDelayMs;
    }

    public void setConsumerDelayMs(long consumerDelayMs) {
        this.consumerDelayMs = consumerDelayMs;
    }

    public long getRelayDelayMs() {
        return relayDelayMs;
    }

    public void setRelayDelayMs(long relayDelayMs) {
        this.relayDelayMs = relayDelayMs;
    }

    public int getRelayBatchSize() {
        return relayBatchSize;
    }

    public void setRelayBatchSize(int relayBatchSize) {
        this.relayBatchSize = relayBatchSize;
    }

    public int getRelayLeaseSeconds() {
        return relayLeaseSeconds;
    }

    public void setRelayLeaseSeconds(int relayLeaseSeconds) {
        this.relayLeaseSeconds = relayLeaseSeconds;
    }
}
