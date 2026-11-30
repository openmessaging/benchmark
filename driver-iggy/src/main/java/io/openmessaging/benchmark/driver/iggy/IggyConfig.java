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


import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.apache.iggy.client.async.reader.PartitionReaderBuilder;
import org.apache.iggy.exception.IggyException;
import org.apache.iggy.message.CommitPolicy;
import org.apache.iggy.message.MessageHeader;
import org.apache.iggy.message.PollOptions;

/**
 * Driver settings read from the driver yaml (see {@code iggy-cluster.yaml}).
 *
 * <p>Unknown keys fail the run at start-up, so a misspelled key cannot silently fall back to its
 * default. The two framework keys every driver yaml carries are declared here for that reason.
 */
public class IggyConfig {

    /** Framework key present in every driver yaml; not read by the driver. */
    public String name;

    /** Framework key present in every driver yaml; not read by the driver. */
    public String driverClass;

    /** Host of the Iggy TCP listener. */
    public String host = "127.0.0.1";

    /** Port of the Iggy TCP listener. */
    public int port = 8090;

    /**
     * Bootstrap addresses as {@code host:port} ({@code host} alone uses {@link #port}). Connections
     * pick the next entry round-robin and fall through to the following one when a dial or login
     * fails. Empty means {@link #host} and {@link #port}. The list gives start-up resilience while a
     * node is down, not load spreading. In a cluster, the SDK keeps one connection per replica and
     * sends each partition request to the primary of the partition, so the load spreads with the
     * primaries, whatever the list holds.
     */
    public List<String> hosts = List.of();

    /** User every connection logs in with. */
    public String username = "iggy";

    /** Password every connection logs in with. */
    public String password = "iggy";

    /**
     * Encrypts every connection with TLS: the admin connection, the producers, the consumers and the
     * links that the SDK opens to the other replicas. Must match {@code [tcp.tls] enabled} of the
     * server. The client checks the server certificate against the host that it dials. Thus {@link
     * #host}, every {@link #hosts} entry and, in a cluster, the {@code cluster.nodes[].ip} of every
     * node must match a subject alternative name of the certificate of that node.
     */
    public boolean tls = false;

    /**
     * PEM file with the CA certificate, or the server certificate, that the client trusts with {@link
     * #tls}. Empty uses the trust store of the JVM. It is not a client certificate. Every worker
     * reads the path on its own host.
     */
    public String tlsCertificate = "";

    /**
     * Netty event loop threads shared by every connection this driver instance opens (admin,
     * producers, consumers). One loop per core is plenty: the loops only do socket I/O and frame
     * decoding. Producing runs on the worker's load threads. Every immediate consumer has its own
     * poll thread, and every deferred consumer has a delivery thread and the thread of its reader.
     * Default is the smaller of 8 and the core count. 0 disables sharing and gives every connection
     * its own single-thread loop, the SDK default.
     */
    public int ioThreads = Math.min(8, Runtime.getRuntime().availableProcessors());

    /** Dial timeout of every connection, in milliseconds. */
    public long connectionTimeoutMs = 3000;

    /**
     * Time a request may wait for its reply before the SDK fails it, in milliseconds. An overloaded
     * partition drops requests without a reply, so this bounds how late such a failure surfaces.
     */
    public long requestTimeoutMs = 30000;

    /**
     * Redial policy after a lost connection: {@code default} (the SDK default, 12 attempts 5 s
     * apart), {@code none}, {@code exponential} (3 attempts, 100 ms doubling up to 5 s) or {@code
     * fixed} ({@link #retryMaxRetries} attempts {@link #retryDelayMs} apart). Requests that were in
     * flight when the connection dropped fail either way; the policy only restores the connection.
     */
    public String retryPolicy = "default";

    /** Redial attempts for {@code retryPolicy: fixed}. */
    public int retryMaxRetries = 12;

    /** Delay between redial attempts for {@code retryPolicy: fixed}, in milliseconds. */
    public long retryDelayMs = 5000;

    /**
     * What the driver does when the SDK cannot tell whether a sent mutation committed, a producer
     * batch or a consumer offset store. The SDK then blocks that partition of the connection until
     * the operation is settled. {@code resolve} replays the kept request with its original id, so the
     * server cannot apply it twice, until the outcome is proved. Later batches for the partition wait
     * and go out afterwards in their original order. {@code abandon} drops the operation at once: its
     * batch counts as failed, though it can have committed, and the partition opens again. A poll
     * that stores its offset ({@code consumerPollMode: immediate} with {@link #consumerAutoCommit})
     * is a read, which the SDK cannot replay. Thus the driver always abandons a lost one.
     */
    public String uncertainOperationPolicy = "resolve";

    /**
     * How long {@code resolve} replays one operation before it abandons it, in milliseconds, checked
     * after each replay. 0 replays until the producer or consumer closes. The default is the default
     * of Kafka's {@code delivery.timeout.ms}.
     */
    public long uncertainOperationTimeoutMs = 120000;

    /**
     * Upper bound on the mutations, producer batches and offset stores, that one connection keeps
     * active or retained for a replay. The SDK default is 256. A send waits for a free slot within
     * its request timeout, so a value below {@link #producerMaxInFlightBatches} throttles the
     * producer. 0 keeps the SDK default.
     */
    public int pendingOperations = 0;

    /**
     * Upper bound on the bytes of the mutations of {@link #pendingOperations}. The SDK default is 64
     * MiB. 0 keeps the SDK default.
     */
    public long pendingOperationBytes = 0;

    /** Stream that holds the benchmark topics. Created when missing. */
    public String streamName = "omb";

    /**
     * Topic options passed at CreateTopic, keyed by server option name (for example {@code
     * durability}, {@code messages_required_to_save}, {@code segment_size}). Values are sent as
     * strings and parsed by the server the way the {@code iggy topic create --set} CLI values are.
     * Empty means server defaults.
     */
    public Map<String, String> topicOptions = Map.of();

    /**
     * Replicas of each partition of a created topic, sent as the {@code replication_factor} topic
     * option. 0 sends nothing, and the server applies its default. Setting it together with {@code
     * replication_factor} in {@link #topicOptions} fails the run at start-up.
     */
    public int replicationFactor = 0;

    /**
     * Delete the topics this driver created when it closes, so repeated runs do not fill the disk.
     * false keeps them, with their data, for example to watch a lagging replica catch up after the
     * load stops.
     */
    public boolean deleteTopicsOnClose = true;

    /** A producer batch is flushed once it holds this many messages. */
    public int producerBatchSize = 1000;

    /** A producer batch is flushed once its payloads reach this many bytes. */
    public long producerBatchBytes = 1024 * 1024;

    /**
     * Time from the first message until a batch becomes ready to send, whatever its size. A ready
     * batch can accept more messages until it fills or the sender takes it.
     */
    public long producerLingerMs = 1;

    /** Batches a producer may have in flight before its send lane stops. 0 disables the cap. */
    public int producerMaxInFlightBatches = 16;

    /**
     * Bytes a producer may hold unacknowledged, across open, queued and in-flight batches, before
     * {@code sendAsync} blocks the worker's load thread. That block is the driver's backpressure.
     *
     * <p>The charge includes payloads and message headers. This is the only bound on accepted data: 0
     * disables backpressure and lets the queue grow without limit. A negative value derives room for
     * {@link #producerMaxInFlightBatches} batches, each with {@link #producerBatchBytes} payload
     * bytes and up to {@link #producerBatchSize} message headers. If the batch cap is also disabled,
     * a negative value resolves to 0.
     */
    public long producerMaxPendingBytes = -1;

    /**
     * Threads shared by every producer in this worker for encoding and submitting batches.
     *
     * <p>The linger timer only moves a batch onto its producer's send queue, so this pool is where
     * the per-batch work actually runs. Sizing it below the core count is deliberate: the Netty loops
     * and the worker's load threads need the rest.
     */
    public int producerFlushThreads = Math.min(4, Runtime.getRuntime().availableProcessors());

    /** Maximum number of messages one consumer poll asks for. */
    public int consumerPollSize = 1000;

    /**
     * How a consumer reads. {@code deferred}: the SDK partition reader reads every owned partition of
     * one primary with one request, which the server holds until messages arrive or {@link
     * #consumerPollMaxWaitMs} ends. {@code immediate}: the driver polls each partition and the server
     * answers at once, also when it has nothing.
     */
    public String consumerPollMode = "deferred";

    /**
     * With {@code consumerPollMode: deferred}, how long the server holds a read that found fewer than
     * {@link #consumerPollMinCount} messages, in milliseconds. A read returns as soon as it has that
     * many messages, so the wait only matters on a quiet partition. 0 answers at once. The server
     * refuses a wait above its {@code deferred_poll_max_wait} (30 s by default).
     */
    public long consumerPollMaxWaitMs = 5000;

    /**
     * With {@code consumerPollMode: deferred}, the messages that end the wait of a read. 1 answers as
     * soon as one message arrives, which gives the lowest end-to-end latency.
     */
    public long consumerPollMinCount = 1;

    /**
     * With {@code consumerPollMode: deferred}, the largest reply body of one read, in bytes. The
     * partitions of one read share it. A first message larger than this comes alone in its reply.
     */
    public long consumerPollMaxBytes = PollOptions.defaults().maxBytes();

    /**
     * With {@code consumerPollMode: deferred}, the messages that a consumer may hold in reads in
     * flight and in batches not yet delivered. 0 keeps the SDK default, the larger of 16,000 and
     * {@link #consumerPollSize}.
     */
    public long consumerPrefetchMessages = 0;

    /**
     * With {@code consumerPollMode: deferred}, the bytes that a consumer may hold in reads in flight
     * and in batches not yet delivered. Must be at least {@link #consumerPollMaxBytes}.
     */
    public long consumerPrefetchBytes = PartitionReaderBuilder.DEFAULT_PREFETCH_BYTES;

    /**
     * With {@code consumerPollMode: deferred}, the pause before a read that the server refused or
     * that failed is sent again, in milliseconds.
     */
    public long consumerRetryIntervalMs = PartitionReaderBuilder.DEFAULT_RETRY_INTERVAL.toMillis();

    /**
     * Polls one consumer may have in flight with {@code consumerPollMode: immediate} and
     * client-cursor mode ({@link #consumerAutoCommit} false), across distinct partitions and never
     * more than one per partition. The server-cursor auto-commit mode always issues one poll at a
     * time, so this setting has no effect there, and neither has it with {@code consumerPollMode:
     * deferred}. 1 reproduces the original one-at-a-time sweep.
     *
     * <p>A consumer owning P partitions and polling them one at a time revisits each once per P round
     * trips, so a message arriving just after its partition was visited waits most of a sweep.
     * Raising this shortens the revisit interval without changing what a single poll asks for, which
     * is the client half of the partition-count latency growth.
     */
    public int consumerPollConcurrency = 1;

    /**
     * true: the server stores the group offset as part of every read (one replicated operation per
     * non-empty read). false: the consumer stores the offset of each partition itself after the
     * benchmark received the messages, at most once per {@link #consumerCommitIntervalMs}.
     */
    public boolean consumerAutoCommit = true;

    /**
     * With {@link #consumerAutoCommit} false, the shortest time between two offset stores of one
     * partition, in milliseconds. 0 stores after every non-empty read, the shape of the Kafka
     * driver's {@code commitAsync}.
     */
    public long consumerCommitIntervalMs = 0;

    /** How a consumer reads, see {@link #consumerPollMode}. */
    enum PollMode {
        DEFERRED,
        IMMEDIATE;

        static PollMode parse(String value) {
            String mode = value == null ? "deferred" : value;
            switch (mode.toLowerCase(Locale.ROOT)) {
                case "deferred":
                    return DEFERRED;
                case "immediate":
                    return IMMEDIATE;
                default:
                    throw new IllegalArgumentException(
                            "Unknown consumerPollMode '" + value + "', expected deferred or immediate");
            }
        }
    }

    PollMode pollMode() {
        return PollMode.parse(consumerPollMode);
    }

    /**
     * The limits and the commit policy of every read of a deferred consumer. With {@link
     * #consumerAutoCommit} the server stores the offset on each read. Without it the reader stores
     * nothing and the consumer commits the delivered positions itself.
     *
     * @return the options, not yet validated
     */
    PollOptions consumerPollOptions() {
        return PollOptions.waitFor(Duration.ofMillis(consumerPollMaxWaitMs))
                .withCount(consumerPollSize)
                .withMinCount(consumerPollMinCount)
                .withMaxBytes(consumerPollMaxBytes)
                .withCommit(consumerAutoCommit ? CommitPolicy.onRead() : CommitPolicy.manual());
    }

    /**
     * Refuses consumer settings that the SDK or the server would refuse later, so that the run fails
     * at start-up instead of in the first consumer.
     *
     * @throws IllegalArgumentException for an unknown mode or a limit outside its range
     */
    void validateConsumer() {
        PollMode mode = pollMode();
        if (consumerPollSize < 1) {
            throw new IllegalArgumentException(
                    "consumerPollSize must be positive, got " + consumerPollSize);
        }
        if (consumerPollConcurrency < 1) {
            throw new IllegalArgumentException(
                    "consumerPollConcurrency must be positive, got " + consumerPollConcurrency);
        }
        if (mode == PollMode.IMMEDIATE) {
            return;
        }
        // consumerPollOptions().validate() below refuses a negative wait too. This check names the
        // key.
        if (consumerPollMaxWaitMs < 0) {
            throw new IllegalArgumentException(
                    "consumerPollMaxWaitMs must be 0 or positive, got " + consumerPollMaxWaitMs);
        }
        // Stricter than the SDK, which takes every value below 1 as its default. The driver
        // documents only 0 for the default.
        if (consumerPrefetchMessages < 0) {
            throw new IllegalArgumentException(
                    "consumerPrefetchMessages must be 0 or positive, got " + consumerPrefetchMessages);
        }
        // The next two checks copy the checks of SDK PartitionReaderBuilder.build(). Keep them equal
        // when the SDK changes.
        if (consumerRetryIntervalMs < 1) {
            throw new IllegalArgumentException(
                    "consumerRetryIntervalMs must be positive, got " + consumerRetryIntervalMs);
        }
        if (consumerPrefetchBytes < consumerPollMaxBytes) {
            throw new IllegalArgumentException(
                    "consumerPrefetchBytes must be at least consumerPollMaxBytes ("
                            + consumerPollMaxBytes
                            + "), got "
                            + consumerPrefetchBytes);
        }
        try {
            consumerPollOptions().validate();
        } catch (IggyException error) {
            throw new IllegalArgumentException(
                    "Invalid deferred poll settings: " + error.getMessage(), error);
        }
    }

    /**
     * Refuses the settings that need no connection to check, so that the run fails at start-up. The
     * driver checks {@link #hosts}, {@link #retryPolicy}, {@link #topicOptions} and {@link
     * #ioThreads} where it builds them.
     *
     * @throws IllegalArgumentException for the first invalid setting
     */
    void validate() {
        // Throws when the derived byte budget overflows.
        resolvedMaxPendingBytes();
        if (producerFlushThreads < 1) {
            throw new IllegalArgumentException("producerFlushThreads must be positive");
        }
        validateConsumer();
        validateConnection();
        UncertainOperations.Policy.parse(uncertainOperationPolicy);
        if (uncertainOperationTimeoutMs < 0) {
            throw new IllegalArgumentException("uncertainOperationTimeoutMs must be 0 or positive");
        }
    }

    /**
     * Refuses connection settings the SDK would refuse at the first connect.
     *
     * @throws IllegalArgumentException for a negative limit, for {@link #tlsCertificate} without
     *     {@link #tls}, or for a {@link #tlsCertificate} that holds no readable certificate
     */
    void validateConnection() {
        if (pendingOperations < 0 || pendingOperationBytes < 0) {
            throw new IllegalArgumentException(
                    "pendingOperations and pendingOperationBytes must be 0 or positive");
        }
        if (replicationFactor < 0) {
            throw new IllegalArgumentException("replicationFactor must be 0 or positive");
        }
        if (hasTlsCertificate() && !tls) {
            // Without TLS the connection stays in clear text, which the file suggests it is not.
            throw new IllegalArgumentException(
                    "tlsCertificate is set but tls is false; set tls: true or remove tlsCertificate");
        }
        if (hasTlsCertificate()) {
            requireCertificate(tlsCertificate);
        }
    }

    /**
     * Whether {@link #tlsCertificate} names a file.
     *
     * @return true when the file replaces the JVM trust store
     */
    boolean hasTlsCertificate() {
        return tlsCertificate != null && !tlsCertificate.isBlank();
    }

    /**
     * Refuses a trust file that the SDK cannot load. The SDK reads it at every connect, and its
     * unchecked error would look like a failed dial of every bootstrap address.
     *
     * @param path the {@link #tlsCertificate} value
     * @throws IllegalArgumentException if the file is unreadable or holds no certificate
     */
    private static void requireCertificate(String path) {
        Collection<? extends Certificate> certificates;
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            certificates = CertificateFactory.getInstance("X.509").generateCertificates(in);
        } catch (IOException | CertificateException | InvalidPathException error) {
            throw new IllegalArgumentException(
                    "tlsCertificate '" + path + "' is not a readable PEM certificate file: " + error, error);
        }
        if (certificates.isEmpty()) {
            throw new IllegalArgumentException("tlsCertificate '" + path + "' holds no certificate");
        }
    }

    /**
     * {@link #producerMaxPendingBytes} with the negative "derive it" case resolved.
     *
     * @return the byte budget one producer may hold unacknowledged, or 0 when unbounded
     */
    long resolvedMaxPendingBytes() {
        if (producerMaxPendingBytes >= 0) {
            return producerMaxPendingBytes;
        }
        if (producerMaxInFlightBatches <= 0) {
            return 0;
        }
        try {
            long headerBytes =
                    Math.multiplyExact(Math.max(1L, producerBatchSize), (long) MessageHeader.SIZE);
            long chargedBatchBytes = Math.addExact(Math.max(1, producerBatchBytes), headerBytes);
            return Math.multiplyExact(chargedBatchBytes, producerMaxInFlightBatches);
        } catch (ArithmeticException error) {
            throw new IllegalArgumentException(
                    "Derived producer byte budget exceeds signed 64-bit range", error);
        }
    }

    /**
     * Poll concurrency after accounting for the server-cursor mode's serial polling contract.
     *
     * @return 1 in auto-commit mode, otherwise the configured positive concurrency
     */
    int effectiveConsumerPollConcurrency() {
        return consumerAutoCommit ? 1 : Math.max(1, consumerPollConcurrency);
    }

    /**
     * The keys of the poll mode that is not active and that differ from their defaults. The driver
     * ignores them, so a yaml written for the other mode gets a warning at start-up.
     *
     * @return {@code key=value} entries, empty when the driver ignores nothing
     */
    List<String> inactivePollKeys() {
        IggyConfig defaults = new IggyConfig();
        List<String> ignored = new ArrayList<>();
        if (pollMode() == PollMode.DEFERRED) {
            addIfChanged(
                    ignored,
                    "consumerPollConcurrency",
                    consumerPollConcurrency,
                    defaults.consumerPollConcurrency);
            return ignored;
        }
        addIfChanged(
                ignored, "consumerPollMaxWaitMs", consumerPollMaxWaitMs, defaults.consumerPollMaxWaitMs);
        addIfChanged(
                ignored, "consumerPollMinCount", consumerPollMinCount, defaults.consumerPollMinCount);
        addIfChanged(
                ignored, "consumerPollMaxBytes", consumerPollMaxBytes, defaults.consumerPollMaxBytes);
        addIfChanged(
                ignored,
                "consumerPrefetchMessages",
                consumerPrefetchMessages,
                defaults.consumerPrefetchMessages);
        addIfChanged(
                ignored, "consumerPrefetchBytes", consumerPrefetchBytes, defaults.consumerPrefetchBytes);
        addIfChanged(
                ignored,
                "consumerRetryIntervalMs",
                consumerRetryIntervalMs,
                defaults.consumerRetryIntervalMs);
        return ignored;
    }

    private static void addIfChanged(List<String> keys, String key, long value, long defaultValue) {
        if (value != defaultValue) {
            keys.add(key + "=" + value);
        }
    }
}
