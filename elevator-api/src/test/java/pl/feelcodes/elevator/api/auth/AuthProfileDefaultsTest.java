package pl.feelcodes.elevator.api.auth;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class AuthProfileDefaultsTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer());

    @Test
    void prod_never_falls_back_to_the_dev_secret_and_keeps_simulate_off() {
        runner.withPropertyValues("spring.profiles.active=prod").run(context -> {
            assertThat(context.getEnvironment().getProperty("elevator.auth.client-secret")).isEmpty();
            assertThat(context.getEnvironment().getProperty("elevator.simulate.enabled")).isEqualTo("false");
        });
    }

    @Test
    void prod_takes_the_secret_from_the_environment() {
        runner.withPropertyValues("spring.profiles.active=prod", "ELEVATOR_CLIENT_SECRET=from-secret").run(context ->
                assertThat(context.getEnvironment().getProperty("elevator.auth.client-secret")).isEqualTo("from-secret"));
    }

    @Test
    void local_profile_works_without_any_setup() {
        runner.run(context -> {
            assertThat(context.getEnvironment().getProperty("elevator.auth.client-secret")).isEqualTo("dev-secret");
            assertThat(context.getEnvironment().getProperty("elevator.simulate.enabled")).isEqualTo("true");
        });
    }
}
