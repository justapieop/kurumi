package dev.justapie.kurumi.infrastructure.common.config;

import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

@Configuration
@EntityScan(basePackages = "dev.justapie.kurumi.infrastructure")
@EnableJpaRepositories(basePackages = "dev.justapie.kurumi.infrastructure")
public class JpaConfiguration {
}
