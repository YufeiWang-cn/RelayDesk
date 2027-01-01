package io.relaydesk;

import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import java.time.Clock;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class RelayDeskApplication {
    public static void main(String[] args) {
        SpringApplication.run(RelayDeskApplication.class, args);
    }

    @Bean
    Jackson2ObjectMapperBuilderCustomizer requireTextFields() {
        // Jackson's scalar coercion switch alone still lets numbers and booleans become strings.
        return builder -> builder.postConfigurer(mapper -> mapper.coercionConfigFor(LogicalType.Textual)
                .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail));
    }

    @Bean
    StartupReadiness startupReadiness(ApplicationAvailability availability) {
        // Spring publishes ACCEPTING_TRAFFIC only after every ApplicationRunner has completed.
        return () -> availability.getReadinessState() == ReadinessState.ACCEPTING_TRAFFIC;
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
