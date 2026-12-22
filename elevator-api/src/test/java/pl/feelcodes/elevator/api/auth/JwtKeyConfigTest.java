package pl.feelcodes.elevator.api.auth;

import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.oauth2.jwt.JwtException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.util.Arrays;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtKeyConfigTest {

    private static final int PKCS8_HEADER_BYTES_RSA_2048 = 26;

    @TempDir
    Path dir;

    private final JwtKeyConfig config = new JwtKeyConfig();

    @Test
    void replicas_sharing_a_pkcs1_key_file_accept_each_others_tokens() throws Exception {
        byte[] pkcs8 = new RSAKeyGenerator(2048).generate().toRSAPrivateKey().getEncoded();
        byte[] pkcs1 = Arrays.copyOfRange(pkcs8, PKCS8_HEADER_BYTES_RSA_2048, pkcs8.length);
        assertReplicasShare(props(pem("RSA PRIVATE KEY", pkcs1)));
    }

    @Test
    void replicas_sharing_a_pkcs8_key_file_accept_each_others_tokens() throws Exception {
        byte[] pkcs8 = new RSAKeyGenerator(2048).generate().toRSAPrivateKey().getEncoded();
        assertReplicasShare(props(pem("PRIVATE KEY", pkcs8)));
    }

    @Test
    void replicas_without_a_key_file_reject_each_others_tokens() throws Exception {
        AuthProperties props = props("");
        RSAKey replicaA = config.rsaKey(props);
        RSAKey replicaB = config.rsaKey(props);
        String token = new TokenService(replicaA, props).issue("rider-1");

        assertThat(config.jwtDecoder(replicaA, props).decode(token).block().getSubject()).isEqualTo("rider-1");
        assertThatThrownBy(() -> config.jwtDecoder(replicaB, props).decode(token).block())
                .isInstanceOf(JwtException.class);
    }

    @Test
    void a_configured_but_missing_key_file_fails_startup() {
        assertThatThrownBy(() -> config.rsaKey(props(dir.resolve("absent.pem").toString())))
                .isInstanceOf(Exception.class);
    }

    @Test
    void a_non_rsa_key_file_fails_startup() throws Exception {
        byte[] ec = KeyPairGenerator.getInstance("EC").generateKeyPair().getPrivate().getEncoded();
        AuthProperties props = props(pem("PRIVATE KEY", ec));
        assertThatThrownBy(() -> config.rsaKey(props))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("RSA private key");
    }

    private void assertReplicasShare(AuthProperties props) throws Exception {
        RSAKey replicaA = config.rsaKey(props);
        RSAKey replicaB = config.rsaKey(props);
        String token = new TokenService(replicaA, props).issue("rider-1");

        assertThat(config.jwtDecoder(replicaB, props).decode(token).block().getSubject()).isEqualTo("rider-1");
        assertThat(replicaB.getKeyID()).isEqualTo(replicaA.getKeyID());
        assertThat(replicaA.toPublicJWK().isPrivate()).isFalse();
    }

    private String pem(String type, byte[] der) throws Exception {
        String body = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(der);
        Path file = dir.resolve("key.pem");
        Files.writeString(file, "-----BEGIN " + type + "-----\n" + body + "\n-----END " + type + "-----\n");
        return file.toString();
    }

    private static AuthProperties props(String keyFile) {
        AuthProperties props = new AuthProperties();
        props.setSigningKeyFile(keyFile);
        return props;
    }
}
