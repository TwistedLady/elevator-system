package pl.feelcodes.elevator.api.config;

import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.pool.ConnectionPoolConfiguration;
import io.r2dbc.spi.ConnectionFactory;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.r2dbc.ConnectionFactoryBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.r2dbc.core.R2dbcEntityOperations;
import org.springframework.data.r2dbc.core.R2dbcEntityTemplate;
import org.springframework.data.r2dbc.repository.config.EnableR2dbcRepositories;

/**
 * Primary datasource → the operational `elevator` DB (Pekko journal + call read-models).
 * Owns the `call` repositories. The BI stats read-models are not in a database — they come from the
 * Spark-produced Parquet file (see the stats package). Boot's single-datasource repository
 * auto-config is disabled on {@code ElevatorApi} so the `call` package binds explicitly to this one.
 */
@Configuration
@EnableR2dbcRepositories(
        basePackages = "pl.feelcodes.elevator.api.call",
        entityOperationsRef = "mainR2dbcEntityOperations")
class MainR2dbcConfig {

    @Bean(destroyMethod = "dispose")
    @Primary
    ConnectionPool mainConnectionFactory(
            @Value("${spring.r2dbc.url}") String url,
            @Value("${spring.r2dbc.username}") String username,
            @Value("${spring.r2dbc.password}") String password,
            @Value("${spring.r2dbc.pool.initial-size}") int initialSize,
            @Value("${spring.r2dbc.pool.max-size}") int maxSize,
            @Value("${spring.r2dbc.pool.max-idle-time}") Duration maxIdleTime,
            @Value("${spring.r2dbc.pool.max-acquire-time}") Duration maxAcquireTime) {
        ConnectionFactory driver =
                ConnectionFactoryBuilder.withUrl(url).username(username).password(password).build();
        return new ConnectionPool(ConnectionPoolConfiguration.builder(driver)
                .initialSize(initialSize)
                .maxSize(maxSize)
                .maxIdleTime(maxIdleTime)
                .maxAcquireTime(maxAcquireTime)
                .build());
    }

    @Bean
    R2dbcEntityOperations mainR2dbcEntityOperations(
            @Qualifier("mainConnectionFactory") ConnectionFactory connectionFactory) {
        return new R2dbcEntityTemplate(connectionFactory);
    }
}
