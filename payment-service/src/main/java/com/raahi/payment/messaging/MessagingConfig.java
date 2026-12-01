package com.raahi.payment.messaging;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;

import java.net.URI;

/**
 * SQS client pointed at ElasticMQ.
 *
 * <p>The endpoint always comes from configuration; no code path here can address
 * real AWS. Credentials are the conventional dummy values the local emulator
 * expects — not secrets, and never logged.</p>
 */
@Configuration
@EnableScheduling
public class MessagingConfig {

    @Bean
    public SqsClient sqsClient(MessagingProperties properties) {
        return SqsClient.builder()
                .endpointOverride(URI.create(properties.getSqsEndpoint()))
                .region(Region.of("us-east-1"))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create("local", "local")))
                .httpClient(UrlConnectionHttpClient.builder().build())
                .build();
    }

    /** ElasticMQ accepts queue URLs of the form {@code endpoint/account/queue}. */
    public static String queueUrl(String endpoint, String queueName) {
        String base = endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
        return base + "/000000000000/" + queueName;
    }
}
