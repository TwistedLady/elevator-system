package pl.feelcodes.elevator.api.auth;

import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ssl.pem.PemContent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;

/**
 * The RSA signing key for passenger JWTs: the private half signs tokens in {@link TokenService}, the
 * public half validates them here and is published at /oauth2/jwks. Loaded from the PEM file at
 * {@code elevator.auth.signing-key-file} so replicas share it; generated in-process when unset.
 */
@Slf4j
@Configuration
class JwtKeyConfig {

    @Bean
    RSAKey rsaKey(AuthProperties props) throws Exception {
        String file = props.getSigningKeyFile();
        if (file == null || file.isBlank()) {
            log.info("[jwt key     ] no signing key file configured, using an in-process key");
            return new RSAKeyGenerator(2048)
                    .keyID("elevator-signing-key")
                    .generate();
        }
        RSAKey key = load(Path.of(file));
        log.info("[jwt key     ] loaded signing key {} from {}", key.getKeyID(), file);
        return key;
    }

    private static RSAKey load(Path file) throws Exception {
        if (!(PemContent.load(file).getPrivateKey() instanceof RSAPrivateCrtKey privateKey)) {
            throw new IllegalStateException("elevator.auth.signing-key-file must hold an RSA private key: " + file);
        }
        RSAPublicKey publicKey = (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(
                new RSAPublicKeySpec(privateKey.getModulus(), privateKey.getPublicExponent()));
        return new RSAKey.Builder(publicKey)
                .privateKey(privateKey)
                .keyIDFromThumbprint()
                .build();
    }

    @Bean
    ReactiveJwtDecoder jwtDecoder(RSAKey rsaKey, AuthProperties props) throws Exception {
        RSAPublicKey publicKey = rsaKey.toRSAPublicKey();
        NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder.withPublicKey(publicKey).build();

        OAuth2TokenValidator<Jwt> audience =
                new JwtClaimValidator<List<String>>(JwtClaimNames.AUD,
                        aud -> aud != null && aud.contains(props.getAudience()));
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(props.getIssuer()), audience));
        return decoder;
    }
}
