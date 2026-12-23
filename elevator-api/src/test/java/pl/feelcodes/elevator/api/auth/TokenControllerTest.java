package pl.feelcodes.elevator.api.auth;

import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TokenControllerTest {

    private TokenController controller;

    @BeforeEach
    void setUp() throws Exception {
        AuthProperties props = new AuthProperties();
        props.setClientSecret("shared");
        RSAKey key = new RSAKeyGenerator(2048).keyID("test-key").generate();
        controller = new TokenController(new TokenService(key, props), props, key);
    }

    @Test
    void a_passenger_gets_a_token() {
        assertThat(controller.issue("shared", new TokenController.TokenRequest("alice")).block().token()).isNotBlank();
    }

    @Test
    void a_subject_that_cannot_name_a_passenger_is_rejected() {
        for (String subject : new String[]{"a|b", "a\nb", "x".repeat(201), " ", null}) {
            assertThatThrownBy(() -> controller.issue("shared", new TokenController.TokenRequest(subject)))
                    .isInstanceOfSatisfying(ResponseStatusException.class,
                            e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        }
    }

    @Test
    void a_wrong_client_secret_is_rejected() {
        assertThatThrownBy(() -> controller.issue("wrong", new TokenController.TokenRequest("alice")))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED));
    }
}
