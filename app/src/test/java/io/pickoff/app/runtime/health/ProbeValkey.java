package io.pickoff.app.runtime.health;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;

/** 이 시험에서만 사용하는 primary, ACL 및 일회용 TLS 인증서. */
final class ProbeValkey extends GenericContainer<ProbeValkey> {
    private static final String ADMIN = "fixture-valkey-admin";
    static final String PASSWORD = "fixture-valkey-probe";
    private String certificate;

    ProbeValkey() {
        super("valkey/valkey:8.1");
        String acl = "user default on >" + ADMIN + " ~* &* +@all\n"
                + "user probe on >" + PASSWORD + " ~probe:write:* +@connection +set +get\n";
        withCopyToContainer(Transferable.of(acl), "/tmp/probe.acl");
        withExposedPorts(6379);
        withCommand("valkey-server", "--port", "0", "--tls-port", "6379", "--tls-auth-clients", "no",
                "--tls-cert-file", "/tmp/probe.crt", "--tls-key-file", "/tmp/probe.key",
                "--tls-ca-cert-file", "/tmp/probe.crt", "--aclfile", "/tmp/probe.acl", "--save", "");
        waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1));
    }

    @Override
    protected void configure() {
        super.configure();
        try {
            installCertificate();
        } catch (Exception failure) {
            throw new IllegalStateException("격리 Valkey의 TLS 인증서를 준비할 수 없습니다.", failure);
        }
    }

    private void installCertificate() throws Exception {
        Path temp = Files.createTempDirectory("pickoff-valkey-");
        Path store = temp.resolve("test.p12");
        String host = getHost();
        String san = host.contains(":") || host.matches("[0-9.]+") ? "IP:" + host : "DNS:" + host;
        try {
            var generator = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                    "-genkeypair", "-alias", "probe", "-keystore", store.toString(), "-storetype", "PKCS12",
                    "-storepass", PASSWORD, "-keyalg", "EC", "-groupname", "secp256r1", "-validity", "2",
                    "-dname", "CN=localhost", "-ext", "SAN=" + san, "-noprompt").start();
            try {
                if (!generator.waitFor(15, TimeUnit.SECONDS) || generator.exitValue() != 0) {
                    throw new IllegalStateException("시험용 keytool 실행 실패");
                }
            } finally {
                generator.destroyForcibly();
            }
            var keys = KeyStore.getInstance(store.toFile(), PASSWORD.toCharArray());
            certificate = pem("CERTIFICATE", keys.getCertificate("probe").getEncoded());
            String privateKey = pem("PRIVATE KEY", keys.getKey("probe", PASSWORD.toCharArray()).getEncoded());
            withCopyToContainer(Transferable.of(certificate), "/tmp/probe.crt");
            withCopyToContainer(Transferable.of(privateKey), "/tmp/probe.key");
        } finally {
            Files.deleteIfExists(store);
            Files.deleteIfExists(temp);
        }
    }

    private static String pem(String type, byte[] der) {
        String encoded = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(der);
        return "-----BEGIN " + type + "-----\n" + encoded + "\n-----END " + type + "-----\n";
    }

    String certificate() { return certificate; }

    void configureClient(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", this::getHost);
        registry.add("spring.data.redis.port", () -> getMappedPort(6379));
        registry.add("spring.data.redis.username", () -> "probe");
        registry.add("spring.data.redis.password", () -> PASSWORD);
        registry.add("spring.data.redis.ssl.bundle", () -> "probe");
        registry.add("spring.ssl.bundle.pem.probe.truststore.certificate", this::certificate);
    }

    String admin(String... arguments) {
        var cli = new ArrayList<>(List.of("valkey-cli", "--tls", "--cacert", "/tmp/probe.crt",
                "--no-auth-warning", "-a", ADMIN, "--raw", "-e"));
        cli.addAll(List.of(arguments));
        try {
            var result = execInContainer(cli.toArray(String[]::new));
            if (result.getExitCode() != 0) throw new AssertionError(result.getStderr());
            return result.getStdout().strip();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        } catch (java.io.IOException failure) {
            throw new AssertionError(failure);
        }
    }

    long calls(String command) {
        var metric = Pattern.compile("(?m)^cmdstat_" + command + ":calls=(\\d+),")
                .matcher(admin("INFO", "commandstats"));
        return metric.find() ? Long.parseLong(metric.group(1)) : 0;
    }

    Set<String> probeKeys() {
        String keys = admin("KEYS", "probe:write:onprem:*");
        return keys.isEmpty() ? Set.of() : Set.of(keys.split("\\R"));
    }
}
