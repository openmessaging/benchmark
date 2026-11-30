/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.openmessaging.benchmark.driver.iggy;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import io.openmessaging.benchmark.driver.BenchmarkProducer;
import io.openmessaging.benchmark.driver.ConsumerCallback;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import org.apache.bookkeeper.stats.StatsLogger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

class IggyTlsTest {

    /**
     * A self-signed certificate for CN=driver-iggy-test, valid until 2126. Only parsed, never served.
     */
    private static final String CERTIFICATE =
            "-----BEGIN CERTIFICATE-----\n"
                    + "MIIBjjCCATOgAwIBAgIUXfj/j1I0PsAsScSPdYb8Knc2v78wCgYIKoZIzj0EAwIw\n"
                    + "GzEZMBcGA1UEAwwQZHJpdmVyLWlnZ3ktdGVzdDAgFw0yNjExMDIxMzQ4NTVaGA8y\n"
                    + "MTI2MTAwOTEzNDg1NVowGzEZMBcGA1UEAwwQZHJpdmVyLWlnZ3ktdGVzdDBZMBMG\n"
                    + "ByqGSM49AgEGCCqGSM49AwEHA0IABOFEVwCkbODPyz7FuxnKtx0oJCXPcmyDJc14\n"
                    + "5huelPdc7WtM3jrPdkw3J6jdgRBAAQDl8B3Xny2yOkhniAwPrx6jUzBRMB0GA1Ud\n"
                    + "DgQWBBRiXqCwtjQJU9r6gVR1mNqh5mRLnDAfBgNVHSMEGDAWgBRiXqCwtjQJU9r6\n"
                    + "gVR1mNqh5mRLnDAPBgNVHRMBAf8EBTADAQH/MAoGCCqGSM49BAMCA0kAMEYCIQDT\n"
                    + "QT4reFoboPecW2mWKQzJbwf+RwyqyxsicWyaKzXbkQIhAMUtdjPDiY0+1txa3dJR\n"
                    + "jQk2ixcJ26LzVMf6SIN0MQlD\n"
                    + "-----END CERTIFICATE-----\n";

    @TempDir Path directory;

    @Test
    void tlsIsOffByDefault() {
        IggyConfig config = new IggyConfig();
        assertFalse(config.tls);
        assertFalse(config.hasTlsCertificate());
        assertDoesNotThrow(config::validateConnection);
    }

    @Test
    void certificateWithoutTlsIsRejected() throws Exception {
        IggyConfig config = new IggyConfig();
        config.tlsCertificate = certificateFile().toString();
        IllegalArgumentException error =
                assertThrows(IllegalArgumentException.class, config::validateConnection);
        assertTrue(error.getMessage().contains("tlsCertificate is set but tls is false"));
    }

    @Test
    void missingCertificateFileIsRejected() {
        IggyConfig config = new IggyConfig();
        config.tls = true;
        config.tlsCertificate = directory.resolve("missing.pem").toString();
        IllegalArgumentException error =
                assertThrows(IllegalArgumentException.class, config::validateConnection);
        assertTrue(error.getMessage().contains(config.tlsCertificate));
    }

    @Test
    void fileWithoutCertificateIsRejected() throws Exception {
        IggyConfig config = new IggyConfig();
        config.tls = true;
        config.tlsCertificate =
                Files.writeString(directory.resolve("not-a-certificate.pem"), "not a certificate\n")
                        .toString();
        IllegalArgumentException error =
                assertThrows(IllegalArgumentException.class, config::validateConnection);
        assertTrue(error.getMessage().contains(config.tlsCertificate));
    }

    @Test
    void tlsWithReadableCertificateOrJvmTrustStorePasses() throws Exception {
        IggyConfig config = new IggyConfig();
        config.tls = true;
        assertDoesNotThrow(config::validateConnection);
        config.tlsCertificate = certificateFile().toString();
        assertTrue(config.hasTlsCertificate());
        assertDoesNotThrow(config::validateConnection);
    }

    /**
     * Proves that {@code tls} reaches the SDK: the first bytes on the wire are a TLS handshake record
     * (0x16) of a TLS version (0x03), where a plaintext client sends its login frame.
     */
    @Test
    @Timeout(30)
    void tlsSendsTheHandshakeBeforeTheLogin() throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<byte[]> firstBytes =
                    CompletableFuture.supplyAsync(
                            () -> {
                                try (Socket socket = listener.accept()) {
                                    return socket.getInputStream().readNBytes(2);
                                } catch (IOException e) {
                                    throw new UncheckedIOException(e);
                                }
                            });
            Path configuration = directory.resolve("tls.yaml");
            Files.writeString(
                    configuration,
                    "host: 127.0.0.1\nport: "
                            + listener.getLocalPort()
                            + "\ntls: true\nretryPolicy: none\nioThreads: 1"
                            + "\nconnectionTimeoutMs: 1000\nrequestTimeoutMs: 2000\n");
            IggyBenchmarkDriver driver = new IggyBenchmarkDriver();
            try {
                assertThrows(
                        RuntimeException.class,
                        () -> driver.initialize(configuration.toFile(), mock(StatsLogger.class)));
            } finally {
                driver.close();
            }
            assertArrayEquals(new byte[] {0x16, 0x03}, firstBytes.get(5, TimeUnit.SECONDS));
        }
    }

    /**
     * Runs against a server with {@code IGGY_TCP_TLS_ENABLED=true} and the development certificate of
     * the Iggy repository ({@code core/certs/iggy_cert.pem}, SAN {@code DNS:localhost}).
     * IGGY_DRIVER_TEST_TLS_CA names its CA ({@code core/certs/iggy_ca_cert.pem}).
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "IGGY_DRIVER_TEST_TLS_PORT", matches = "[0-9]+")
    @EnabledIfEnvironmentVariable(named = "IGGY_DRIVER_TEST_TLS_CA", matches = ".+")
    @Timeout(60)
    void tlsServerDeliversEveryMessage() throws Exception {
        int count = 64;
        CountDownLatch received = new CountDownLatch(count);
        ConsumerCallback callback =
                new ConsumerCallback() {
                    @Override
                    public void messageReceived(byte[] payload, long timestamp) {
                        received.countDown();
                    }

                    @Override
                    public void messageReceived(ByteBuffer payload, long timestamp) {
                        received.countDown();
                    }
                };
        try (IggyBenchmarkDriver driver = new IggyBenchmarkDriver()) {
            driver.initialize(tlsServerConfig("localhost").toFile(), mock(StatsLogger.class));
            driver.createTopic("messages", 2).get(10, TimeUnit.SECONDS);
            driver.createConsumer("messages", "readers", callback).get(10, TimeUnit.SECONDS);
            BenchmarkProducer producer = driver.createProducer("messages").get(10, TimeUnit.SECONDS);
            List<CompletableFuture<Void>> sends = new ArrayList<>();
            for (int index = 0; index < count; index++) {
                sends.add(producer.sendAsync(Optional.empty(), new byte[16]));
            }
            CompletableFuture.allOf(sends.toArray(new CompletableFuture[0])).get(15, TimeUnit.SECONDS);
            assertTrue(received.await(15, TimeUnit.SECONDS));
        }
    }

    /** The certificate names DNS:localhost only, and the client checks the dialed host against it. */
    @Test
    @EnabledIfEnvironmentVariable(named = "IGGY_DRIVER_TEST_TLS_PORT", matches = "[0-9]+")
    @EnabledIfEnvironmentVariable(named = "IGGY_DRIVER_TEST_TLS_CA", matches = ".+")
    @Timeout(60)
    void tlsServerRefusesAHostThatTheCertificateDoesNotName() throws Exception {
        Path configuration = tlsServerConfig("127.0.0.1");
        IggyBenchmarkDriver driver = new IggyBenchmarkDriver();
        try {
            RuntimeException error =
                    assertThrows(
                            RuntimeException.class,
                            () -> driver.initialize(configuration.toFile(), mock(StatsLogger.class)));
            assertTrue(hasCause(error, SSLException.class), () -> "not a TLS failure: " + error);
        } finally {
            driver.close();
        }
    }

    private Path certificateFile() throws IOException {
        return Files.writeString(directory.resolve("trusted.pem"), CERTIFICATE);
    }

    private Path tlsServerConfig(String host) throws IOException {
        return Files.writeString(
                directory.resolve("tls-server.yaml"),
                "host: "
                        + host
                        + "\nport: "
                        + System.getenv("IGGY_DRIVER_TEST_TLS_PORT")
                        + "\nstreamName: driver-tls-"
                        + UUID.randomUUID()
                        + "\ntls: true\ntlsCertificate: "
                        + System.getenv("IGGY_DRIVER_TEST_TLS_CA")
                        + "\nretryPolicy: none\nioThreads: 2\n");
    }

    private static boolean hasCause(Throwable error, Class<? extends Throwable> type) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (type.isInstance(current)) {
                return true;
            }
        }
        return false;
    }
}
