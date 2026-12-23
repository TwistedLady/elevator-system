package pl.feelcodes.elevator.api.config;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.reactive.WebFluxTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.test.web.reactive.server.WebTestClient;
import pl.feelcodes.elevator.api.auth.SecurityConfig;

@WebFluxTest(controllers = ConfigController.class)
@Import({SecurityConfig.class, WebConfig.class})
class CorsTest {

    @Autowired
    WebTestClient client;

    @MockBean
    ElevatorLimits limits;

    @MockBean
    ReactiveJwtDecoder jwtDecoder;

    @Test
    void any_origin_may_read_but_never_with_credentials() {
        client.get().uri("http://api.local/api/config")
                .header("Origin", "http://elsewhere.example")
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("Access-Control-Allow-Origin", "*")
                .expectHeader().doesNotExist("Access-Control-Allow-Credentials");
    }

    @Test
    void preflight_still_allows_a_bearer_token_call() {
        client.options().uri("http://api.local/api/call")
                .header("Origin", "http://elsewhere.example")
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "authorization, content-type")
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("Access-Control-Allow-Origin", "*")
                .expectHeader().valueEquals("Access-Control-Allow-Headers", "authorization, content-type")
                .expectHeader().doesNotExist("Access-Control-Allow-Credentials");
    }
}
