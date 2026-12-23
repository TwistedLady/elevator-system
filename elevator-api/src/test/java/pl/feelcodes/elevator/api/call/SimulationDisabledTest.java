package pl.feelcodes.elevator.api.call;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.reactive.WebFluxTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.test.web.reactive.server.WebTestClient;
import pl.feelcodes.elevator.api.auth.SecurityConfig;
import pl.feelcodes.elevator.api.config.ElevatorLimits;

import static org.mockito.Mockito.verifyNoInteractions;

@WebFluxTest(controllers = SimulationController.class, properties = "elevator.simulate.enabled=false")
@Import(SecurityConfig.class)
class SimulationDisabledTest {

    @Autowired
    WebTestClient client;

    @MockBean
    CallService callService;

    @MockBean
    CallStatusRepository callStatusRepository;

    @MockBean
    ElevatorLimits limits;

    @MockBean
    ReactiveJwtDecoder jwtDecoder;

    @Test
    void simulate_is_not_found_and_places_no_calls() {
        client.post().uri("/api/simulate").exchange().expectStatus().isNotFound();
        verifyNoInteractions(callService);
    }

    @Test
    void progress_is_not_found() {
        client.get().uri("/api/simulate/progress?runId=abc").exchange().expectStatus().isNotFound();
        verifyNoInteractions(callStatusRepository);
    }
}
