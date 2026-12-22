package pl.feelcodes.elevator.api.config;

import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.spi.ConnectionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class MainR2dbcConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withInitializer(context -> context.getBeanFactory()
                    .setConversionService(ApplicationConversionService.getSharedInstance()))
            .withUserConfiguration(MainR2dbcConfig.class);

    @Test
    void the_main_datasource_is_a_bounded_pool() {
        runner.run(context -> assertThat(maxSize(context.getBean(ConnectionFactory.class))).isEqualTo(10));
    }

    @Test
    void the_pool_size_is_configurable_and_the_pool_closes_with_the_context() {
        runner.withPropertyValues("ELEVATOR_PG_POOL_SIZE=3").run(context -> {
            ConnectionPool pool = context.getBean(ConnectionPool.class);
            assertThat(maxSize(pool)).isEqualTo(3);
            context.close();
            assertThat(pool.isDisposed()).isTrue();
        });
    }

    private static int maxSize(ConnectionFactory factory) {
        assertThat(factory).isInstanceOf(ConnectionPool.class);
        return ((ConnectionPool) factory).getMetrics().orElseThrow().getMaxAllocatedSize();
    }
}
