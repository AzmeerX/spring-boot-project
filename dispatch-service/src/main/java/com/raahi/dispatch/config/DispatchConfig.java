package com.raahi.dispatch.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.net.URI;
import java.time.Clock;

/**
 * Wires the DynamoDB client and the application clock.
 *
 * <p>The client always points at the configured endpoint (DynamoDB Local by
 * default) with static dummy credentials. There is no path to real AWS: no
 * credential chain, no region discovery, no metadata lookup.</p>
 */
@Configuration
@EnableConfigurationProperties(DispatchProperties.class)
public class DispatchConfig {

    @Bean(destroyMethod = "close")
    public DynamoDbClient dynamoDbClient(DispatchProperties properties) {
        DispatchProperties.DynamoDb dynamoDb = properties.getDynamoDb();
        return DynamoDbClient.builder()
                .endpointOverride(URI.create(dynamoDb.getEndpoint()))
                .region(Region.of(dynamoDb.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(dynamoDb.getAccessKey(), dynamoDb.getSecretKey())))
                // Small synchronous HTTP client: no Netty event loop to manage.
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .build();
    }

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
