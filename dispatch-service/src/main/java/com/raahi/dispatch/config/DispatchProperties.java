package com.raahi.dispatch.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import javax.validation.constraints.DecimalMin;
import javax.validation.constraints.Min;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.time.Duration;

/**
 * Typed configuration for the Dispatch Service.
 *
 * <p>Every operational knob is here rather than in code: endpoints, table names,
 * search radius limits, staleness and the geohash cell budget. The defaults are
 * the local-development values; Docker Compose overrides them per environment.</p>
 */
@Validated
@ConfigurationProperties(prefix = "raahi.dispatch")
public class DispatchProperties {

    private final DynamoDb dynamoDb = new DynamoDb();
    private final Search search = new Search();

    public DynamoDb getDynamoDb() {
        return dynamoDb;
    }

    public Search getSearch() {
        return search;
    }

    /** Connection and table names for DynamoDB (Local by default). */
    public static class DynamoDb {

        @NotBlank
        private String endpoint = "http://localhost:8000";

        @NotBlank
        private String region = "us-east-1";

        /** Dummy local credentials; never real AWS keys. */
        @NotBlank
        private String accessKey = "local";

        @NotBlank
        private String secretKey = "local";

        @NotBlank
        private String driversTable = "raahi-drivers";

        @NotBlank
        private String assignmentsTable = "raahi-assignments";

        @NotBlank
        private String outboxTable = "raahi-dispatch-outbox";

        @NotBlank
        private String inboxTable = "raahi-dispatch-inbox";

        /** Tombstones for cancelled trips, so a late TripRequested cannot dispatch. */
        @NotBlank
        private String cancellationsTable = "raahi-dispatch-cancellations";
    private String incidentsTable = "raahi-dispatch-incidents";

        /** How long to wait for a freshly created table/index to become ACTIVE. */
        @NotNull
        private Duration tableReadyTimeout = Duration.ofSeconds(60);

        public String getEndpoint() {
            return endpoint;
        }

        public void setEndpoint(String endpoint) {
            this.endpoint = endpoint;
        }

        public String getRegion() {
            return region;
        }

        public void setRegion(String region) {
            this.region = region;
        }

        public String getAccessKey() {
            return accessKey;
        }

        public void setAccessKey(String accessKey) {
            this.accessKey = accessKey;
        }

        public String getSecretKey() {
            return secretKey;
        }

        public void setSecretKey(String secretKey) {
            this.secretKey = secretKey;
        }

        public String getDriversTable() {
            return driversTable;
        }

        public void setDriversTable(String driversTable) {
            this.driversTable = driversTable;
        }

        public String getAssignmentsTable() {
            return assignmentsTable;
        }

        public void setAssignmentsTable(String assignmentsTable) {
            this.assignmentsTable = assignmentsTable;
        }

        public String getOutboxTable() {
            return outboxTable;
        }

        public void setOutboxTable(String outboxTable) {
            this.outboxTable = outboxTable;
        }

        public String getInboxTable() {
            return inboxTable;
        }

        public void setInboxTable(String inboxTable) {
            this.inboxTable = inboxTable;
        }

        public String getCancellationsTable() {
            return cancellationsTable;
        }

        public void setCancellationsTable(String cancellationsTable) {
            this.cancellationsTable = cancellationsTable;
        }

    public String getIncidentsTable() {
        return incidentsTable;
    }

    public void setIncidentsTable(String incidentsTable) {
        this.incidentsTable = incidentsTable;
    }

        public Duration getTableReadyTimeout() {
            return tableReadyTimeout;
        }

        public void setTableReadyTimeout(Duration tableReadyTimeout) {
            this.tableReadyTimeout = tableReadyTimeout;
        }
    }

    /** Nearby-search and indexing knobs. */
    public static class Search {

        @NotNull
        @DecimalMin(value = "0.1")
        private BigDecimal defaultRadiusKm = new BigDecimal("5");

        @NotNull
        @DecimalMin(value = "0.1")
        private BigDecimal maxRadiusKm = new BigDecimal("10");

        /**
         * A position older than this is treated as unknown: the driver still
         * exists but is not ranked, because dispatching to a stale position
         * would promise an ETA nobody can meet.
         */
        @NotNull
        private Duration staleLocationAfter = Duration.ofMinutes(5);

        /** Geohash precision used for the stored cell and the candidate query. */
        @Min(2)
        private int cellPrecision = 5;

        /**
         * Upper bound on index queries for one search. A radius that would need
         * more cells than this is rejected instead of fanned out.
         */
        @Min(1)
        private int maxCellsPerSearch = 64;

        public BigDecimal getDefaultRadiusKm() {
            return defaultRadiusKm;
        }

        public void setDefaultRadiusKm(BigDecimal defaultRadiusKm) {
            this.defaultRadiusKm = defaultRadiusKm;
        }

        public BigDecimal getMaxRadiusKm() {
            return maxRadiusKm;
        }

        public void setMaxRadiusKm(BigDecimal maxRadiusKm) {
            this.maxRadiusKm = maxRadiusKm;
        }

        public Duration getStaleLocationAfter() {
            return staleLocationAfter;
        }

        public void setStaleLocationAfter(Duration staleLocationAfter) {
            this.staleLocationAfter = staleLocationAfter;
        }

        public int getCellPrecision() {
            return cellPrecision;
        }

        public void setCellPrecision(int cellPrecision) {
            this.cellPrecision = cellPrecision;
        }

        public int getMaxCellsPerSearch() {
            return maxCellsPerSearch;
        }

        public void setMaxCellsPerSearch(int maxCellsPerSearch) {
            this.maxCellsPerSearch = maxCellsPerSearch;
        }
    }
}
