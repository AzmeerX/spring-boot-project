package com.raahi.dispatch;

import org.springframework.boot.SpringApplication;
import com.raahi.dispatch.auth.InternalAuthProperties;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/**
 * Entry point of the Raahi Dispatch Service.
 *
 * <p>Owns driver availability, live locations and the assignment of a driver to
 * a trip. It is an independent deployable: its own database (DynamoDB), its own
 * configuration, no shared schema with the Trip Service. The two services meet
 * at an HTTP boundary today and at an event boundary in milestone 4.</p>
 */
@SpringBootApplication
// Declared here, not only on the @Component: @WebMvcTest slices include the
// filter but not component-scanned properties beans, and the filter needs one.
@EnableConfigurationProperties(InternalAuthProperties.class)
public class DispatchServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(DispatchServiceApplication.class, args);
    }
}
