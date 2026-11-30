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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.openmessaging.benchmark.driver.ConsumerCallback;
import java.io.File;
import java.lang.reflect.Constructor;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.apache.iggy.client.async.reader.ReadException;
import org.apache.iggy.client.async.tcp.AsyncIggyTcpClient;
import org.apache.iggy.exception.IggyErrorCode;
import org.apache.iggy.exception.IggyOperationException;
import org.apache.iggy.exception.IggyServerException;
import org.apache.iggy.identifier.ConsumerId;
import org.apache.iggy.identifier.StreamId;
import org.apache.iggy.identifier.TopicId;
import org.apache.iggy.message.Checkpoint;
import org.apache.iggy.message.CommitPolicy;
import org.apache.iggy.message.HeaderValue;
import org.apache.iggy.message.Message;
import org.apache.iggy.message.MessageHeader;
import org.apache.iggy.message.MessageId;
import org.apache.iggy.message.PollOptions;
import org.apache.iggy.message.PolledMessages;
import org.apache.iggy.message.PollingKind;
import org.apache.iggy.message.PollingStrategy;
import org.apache.iggy.partition.PartitionContext;
import org.apache.iggy.topic.TopicOptionKey;
import org.apache.iggy.topic.TopicOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class IggyReaderConsumerTest {
    private static final StreamId STREAM = StreamId.of("omb");
    private static final TopicId TOPIC = TopicId.of("topic");
    private static final ConsumerId GROUP = ConsumerId.of("group");

    @Test
    void autoCommitDeliversEveryMessageAndStoresNothing() throws Exception {
        Fixture fixture = new Fixture(true, 0);
        fixture.consumer.deliver(batch(0, 0, 3));
        assertEquals(List.of(0, 1, 2), fixture.delivered);
        assertEquals(List.of(), fixture.reader.commits);
        fixture.consumer.close();
        assertTrue(fixture.reader.closed);
    }

    @Test
    void clientCommitStoresTheLastDeliveredMessageOfEveryBatch() throws Exception {
        Fixture fixture = new Fixture(false, 0);
        fixture.consumer.deliver(batch(0, 0, 3));
        assertEquals(List.of(2L), fixture.reader.committedOffsets());

        // One store per partition at a time: the next batch waits for the reply.
        fixture.consumer.deliver(batch(0, 3, 2));
        assertEquals(List.of(2L), fixture.reader.committedOffsets());
        fixture.reader.stores.get(0).complete(null);
        fixture.consumer.maintainCommits(false);
        assertEquals(List.of(2L, 4L), fixture.reader.committedOffsets());

        fixture.consumer.deliver(batch(1, 7, 1));
        assertEquals(List.of(2L, 4L, 7L), fixture.reader.committedOffsets());
    }

    @Test
    void commitIntervalHoldsBackLaterStoresAndCloseStoresTheLatest() throws Exception {
        Fixture fixture = new Fixture(false, 60_000);
        fixture.reader.completeStores = true;
        fixture.consumer.deliver(batch(0, 0, 1));
        fixture.consumer.deliver(batch(0, 1, 1));
        fixture.consumer.maintainCommits(false);
        assertEquals(List.of(0L), fixture.reader.committedOffsets());

        fixture.consumer.close();
        assertEquals(List.of(0L, 1L), fixture.reader.committedOffsets());
        assertTrue(fixture.reader.closed);
    }

    @Test
    void uncertainStoreHoldsBackTheNextStoreUntilItIsResolved() throws Exception {
        Fixture fixture = new Fixture(false, 0);
        CompletableFuture<byte[]> resolved = new CompletableFuture<>();
        when(fixture.client.resolveOperation(anyLong(), any(Duration.class))).thenReturn(resolved);
        fixture.consumer.deliver(batch(0, 0, 1));
        fixture
                .reader
                .stores
                .get(0)
                .completeExceptionally(new IggyOperationException(IggyErrorCode.OPERATION_UNCERTAIN, 9));
        fixture.consumer.maintainCommits(true);
        verify(fixture.client).resolveOperation(eq(9L), any(Duration.class));
        fixture.consumer.deliver(batch(0, 1, 1));
        fixture.consumer.maintainCommits(true);
        assertEquals(List.of(0L), fixture.reader.committedOffsets());

        resolved.complete(new byte[0]);
        fixture.consumer.maintainCommits(true);
        assertEquals(List.of(0L, 1L), fixture.reader.committedOffsets());
    }

    @Test
    void uncertainStoreOfAPartitionThatLeftIsStillSettled() throws Exception {
        Fixture fixture = new Fixture(false, 0);
        CompletableFuture<byte[]> resolved = new CompletableFuture<>();
        when(fixture.client.resolveOperation(anyLong(), any(Duration.class))).thenReturn(resolved);
        fixture.consumer.deliver(batch(0, 0, 1));
        fixture.reader.partitions = List.of(1L);
        fixture
                .reader
                .stores
                .get(0)
                .completeExceptionally(new IggyOperationException(IggyErrorCode.OPERATION_UNCERTAIN, 9));
        fixture.consumer.maintainCommits(false);
        // The kept operation blocks the reads of the partition on this connection.
        verify(fixture.client).resolveOperation(eq(9L), any(Duration.class));

        // The partition comes back before the settle ends, so its next store waits for the settle.
        fixture.reader.partitions = List.of(0L, 1L);
        fixture.consumer.deliver(batch(0, 5, 1));
        fixture.consumer.maintainCommits(false);
        assertEquals(List.of(0L), fixture.reader.committedOffsets());

        resolved.complete(new byte[0]);
        fixture.consumer.maintainCommits(false);
        assertEquals(List.of(0L, 5L), fixture.reader.committedOffsets());
    }

    @Test
    void quietPartitionStoresItsPositionWhileAnotherHasABacklog() throws Exception {
        Fixture fixture = new Fixture(false, 0);
        fixture.consumer.deliver(batch(0, 0, 1));
        // The store of offset 0 is in flight, so offset 1 waits for its reply.
        fixture.consumer.deliver(batch(0, 1, 1));
        fixture.reader.stores.get(0).complete(null);
        // Every wait of the delivery thread returns a batch of partition 1. Its first store stays
        // in flight, so partition 1 sends one store only.
        AtomicLong offset = new AtomicLong(100);
        fixture.reader.backlog = () -> batch(1, offset.getAndIncrement(), 1);
        fixture.consumer.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!fixture.reader.committedOffsets().contains(1L) && System.nanoTime() - deadline < 0) {
            Thread.sleep(1);
        }
        boolean stored = fixture.reader.committedOffsets().contains(1L);

        fixture.reader.backlog = null;
        fixture.reader.completeStores = true;
        fixture.reader.stores.forEach(store -> store.complete(null));
        fixture.consumer.close();
        assertTrue(stored, "partition 0 stored offset 1 only after the backlog");
    }

    @Test
    void storeRefusedForAReassignedPartitionIsNotRetried() throws Exception {
        Fixture fixture = new Fixture(false, 0);
        fixture.consumer.deliver(batch(0, 0, 1));
        fixture.consumer.deliver(batch(0, 1, 1));
        fixture.reader.stores.get(0).completeExceptionally(new IggyServerException(5009));
        fixture.consumer.maintainCommits(true);
        assertEquals(List.of(0L), fixture.reader.committedOffsets());

        // A partition that left the assignment is dropped once nothing of it is in flight.
        fixture.reader.partitions = List.of(1L);
        fixture.consumer.maintainCommits(true);
        fixture.reader.partitions = List.of(0L, 1L);
        fixture.consumer.deliver(batch(0, 5, 1));
        assertEquals(List.of(0L, 5L), fixture.reader.committedOffsets());
    }

    @Test
    void ownedPartitionsFollowEveryAssignmentChange() throws Exception {
        Fixture fixture = new Fixture(false, 0);
        fixture.consumer.deliver(batch(0, 0, 1));
        // The store of offset 0 is in flight, so offset 1 waits. This pass reads the assignment
        // {0, 1}.
        fixture.consumer.deliver(batch(0, 1, 1));
        fixture.consumer.maintainCommits(false);
        assertEquals(List.of(0L), fixture.reader.committedOffsets());

        // Partition 0 leaves. Its position is dropped and offset 1 is not stored.
        fixture.reader.partitions = List.of(1L);
        fixture.reader.stores.get(0).complete(null);
        fixture.consumer.maintainCommits(false);
        assertEquals(List.of(0L), fixture.reader.committedOffsets());

        // Partition 0 comes back. Offset 3 waits for the store of offset 2, then the pass sends it.
        fixture.reader.partitions = List.of(0L, 1L);
        fixture.consumer.deliver(batch(0, 2, 1));
        fixture.consumer.deliver(batch(0, 3, 1));
        fixture.reader.stores.get(1).complete(null);
        fixture.consumer.maintainCommits(false);
        assertEquals(List.of(0L, 2L, 3L), fixture.reader.committedOffsets());
    }

    @Test
    void undecodableMessageIsSkippedAndAStoppedPartitionReadsOn() throws Exception {
        Fixture fixture = new Fixture(true, 0);
        PollingStrategy after = batch(1, 4, 1).continuation().orElseThrow();
        fixture.consumer.onReadFailure(
                readFailure(1, new IggyServerException(4100), Optional.of(after)));
        fixture.consumer.onReadFailure(readFailure(2, new IggyServerException(87), Optional.empty()));
        fixture.consumer.onReadFailure(readFailure(3, new IggyServerException(5009), Optional.empty()));
        fixture.consumer.onReadFailure(
                readFailure(-1, new IllegalStateException("whole reader"), Optional.empty()));

        assertEquals(2, fixture.reader.seeks.size());
        assertEquals(Map.entry(1L, after), fixture.reader.seeks.get(0));
        assertEquals(2L, fixture.reader.seeks.get(1).getKey());
        assertEquals(PollingKind.Next, fixture.reader.seeks.get(1).getValue().kind());
    }

    @Test
    void stoppedPartitionReadsOnAfterItsLastDeliveredMessage() throws Exception {
        Fixture fixture = new Fixture(false, 0);
        PolledMessages last = batch(0, 3, 2);
        // The store of offset 2 stays in flight, so offset 4 waits and the stored offset lags.
        fixture.consumer.deliver(batch(0, 0, 3));
        fixture.consumer.deliver(last);
        fixture.consumer.deliver(batch(1, 0, 1));
        fixture.reader.stores.get(1).completeExceptionally(new IggyServerException(5009));
        fixture.consumer.maintainCommits(true);

        fixture.consumer.onReadFailure(
                readFailure(
                        0,
                        new IggyServerException(IggyErrorCode.INVALID_SIZE_BYTES.getCode()),
                        Optional.empty()));
        // A lost history, a revoked partition and a partition without a delivery read on from the
        // stored offset.
        fixture.consumer.onReadFailure(
                readFailure(
                        0,
                        new IggyServerException(IggyErrorCode.HISTORY_UNAVAILABLE.getCode()),
                        Optional.empty()));
        fixture.consumer.onReadFailure(
                readFailure(
                        1, new IggyServerException(IggyErrorCode.UNAUTHORIZED.getCode()), Optional.empty()));
        fixture.consumer.onReadFailure(
                readFailure(
                        2, new IggyServerException(IggyErrorCode.UNAUTHORIZED.getCode()), Optional.empty()));

        assertEquals(4, fixture.reader.seeks.size());
        assertEquals(Map.entry(0L, last.continuation().orElseThrow()), fixture.reader.seeks.get(0));
        for (Map.Entry<Long, PollingStrategy> seek : fixture.reader.seeks.subList(1, 4)) {
            assertEquals(PollingKind.Next, seek.getValue().kind());
        }
    }

    @Test
    void deferredIsTheDefaultPollModeAndMapsAutoCommitToTheCommitPolicy() {
        IggyConfig config = new IggyConfig();
        assertEquals(IggyConfig.PollMode.DEFERRED, config.pollMode());
        PollOptions options = config.consumerPollOptions();
        assertEquals(Duration.ofMillis(5000), options.maxWait());
        assertEquals(1000, options.count());
        assertEquals(1, options.minCount());
        assertEquals(CommitPolicy.onRead(), options.commit());
        config.consumerAutoCommit = false;
        assertEquals(CommitPolicy.manual(), config.consumerPollOptions().commit());
        config.consumerPollMode = "Immediate";
        assertEquals(IggyConfig.PollMode.IMMEDIATE, config.pollMode());
        config.validateConsumer();
    }

    @Test
    void invalidDeferredSettingsFailAtStartUp() {
        IggyConfig unknownMode = new IggyConfig();
        unknownMode.consumerPollMode = "eager";
        assertThrows(IllegalArgumentException.class, unknownMode::validateConsumer);

        IggyConfig smallPrefetch = new IggyConfig();
        smallPrefetch.consumerPrefetchBytes = smallPrefetch.consumerPollMaxBytes - 1;
        assertThrows(IllegalArgumentException.class, smallPrefetch::validateConsumer);

        IggyConfig minAboveCount = new IggyConfig();
        minAboveCount.consumerPollMinCount = minAboveCount.consumerPollSize + 1;
        assertThrows(IllegalArgumentException.class, minAboveCount::validateConsumer);

        IggyConfig negativeWait = new IggyConfig();
        negativeWait.consumerPollMaxWaitMs = -1;
        assertThrows(IllegalArgumentException.class, negativeWait::validateConsumer);

        // Immediate polling ignores the deferred settings.
        smallPrefetch.consumerPollMode = "immediate";
        smallPrefetch.validateConsumer();
    }

    @Test
    void keysOfTheInactivePollModeAreReported() {
        IggyConfig config = new IggyConfig();
        assertEquals(List.of(), config.inactivePollKeys());
        config.consumerPollConcurrency = 4;
        assertEquals(List.of("consumerPollConcurrency=4"), config.inactivePollKeys());
        config.consumerPollMode = "immediate";
        assertEquals(List.of(), config.inactivePollKeys());
        config.consumerPrefetchBytes = 1;
        assertEquals(List.of("consumerPrefetchBytes=1"), config.inactivePollKeys());
    }

    @ParameterizedTest
    @ValueSource(strings = {"iggy-cluster.yaml", "iggy-cluster-persisted.yaml"})
    void shippedDriverFilesUseDeferredPollingAndPassValidation(String file) throws Exception {
        IggyConfig config = shippedConfig(file);
        config.validate();
        IggyBenchmarkDriver.topicOptions(config);
        assertEquals(IggyConfig.PollMode.DEFERRED, config.pollMode());
        assertEquals(List.of(), config.inactivePollKeys());
    }

    @ParameterizedTest
    @ValueSource(strings = {"iggy-cluster.yaml", "iggy-cluster-persisted.yaml"})
    void shippedDriverFilesSetOnlyTopicOptionsTheSdkKnows(String file) throws Exception {
        IggyConfig config = shippedConfig(file);
        Set<String> known =
                Arrays.stream(TopicOptionKey.values())
                        .map(TopicOptionKey::value)
                        .collect(Collectors.toSet());
        for (String key : config.topicOptions.keySet()) {
            assertTrue(known.contains(key), file + " sets unknown topic option " + key);
        }
        // The SDK refuses a durability value other than lowercase replicated or persisted.
        TopicOptions.withDurabilityDefaults(IggyBenchmarkDriver.topicOptions(config));
    }

    @Test
    void persistedDriverFileCreatesPersistedTopics() throws Exception {
        assertEquals(
                "persisted", shippedConfig("iggy-cluster-persisted.yaml").topicOptions.get("durability"));
    }

    @Test
    void replicationFactorIsSentAsTopicOptionUnlessTopicOptionsSetIt() {
        IggyConfig config = new IggyConfig();
        assertEquals(Map.of(), IggyBenchmarkDriver.topicOptions(config));
        config.replicationFactor = 3;
        assertEquals(
                Map.of(TopicOptionKey.REPLICATION_FACTOR.value(), HeaderValue.fromUint32(3)),
                IggyBenchmarkDriver.topicOptions(config));
        config.topicOptions = Map.of("replication_factor", "2");
        assertThrows(IllegalArgumentException.class, () -> IggyBenchmarkDriver.topicOptions(config));
    }

    private static IggyConfig shippedConfig(String file) throws Exception {
        return IggyBenchmarkDriver.readConfig(new File(file));
    }

    private static ReadException readFailure(
            long partition, Throwable cause, Optional<PollingStrategy> skip) throws Exception {
        // The SDK creates read failures only inside its reader.
        Constructor<ReadException> constructor =
                ReadException.class.getDeclaredConstructor(
                        OptionalLong.class, Throwable.class, Optional.class);
        constructor.setAccessible(true);
        return constructor.newInstance(
                partition < 0 ? OptionalLong.empty() : OptionalLong.of(partition), cause, skip);
    }

    private static PolledMessages batch(long partition, long firstOffset, int count) {
        List<Message> messages = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            long offset = firstOffset + index;
            MessageHeader header =
                    new MessageHeader(
                            BigInteger.ZERO,
                            MessageId.serverGenerated(),
                            BigInteger.valueOf(offset),
                            BigInteger.ZERO,
                            BigInteger.valueOf(offset * 1000),
                            0L,
                            4L,
                            BigInteger.ZERO);
            messages.add(Message.of(header, ByteBuffer.allocate(4).putInt((int) offset).array(), null));
        }
        return new PolledMessages(
                partition,
                BigInteger.valueOf(firstOffset + count - 1),
                (long) count,
                messages,
                PartitionContext.EMPTY);
    }

    private static final class Fixture {
        final AsyncIggyTcpClient client = mock(AsyncIggyTcpClient.class);
        final FakeReader reader = new FakeReader();
        final List<Integer> delivered = new ArrayList<>();
        final IggyReaderConsumer consumer;

        Fixture(boolean autoCommit, long commitIntervalMs) {
            when(client.close()).thenReturn(CompletableFuture.completedFuture(null));
            when(client.abandonOperation(anyLong())).thenReturn(CompletableFuture.completedFuture(null));
            IggyConfig config = new IggyConfig();
            config.consumerAutoCommit = autoCommit;
            config.consumerCommitIntervalMs = commitIntervalMs;
            ConsumerCallback callback =
                    new ConsumerCallback() {
                        @Override
                        public void messageReceived(byte[] payload, long publishTimestamp) {
                            delivered.add(ByteBuffer.wrap(payload).getInt());
                        }

                        @Override
                        public void messageReceived(ByteBuffer payload, long publishTimestamp) {
                            delivered.add(payload.getInt());
                        }
                    };
            consumer = new IggyReaderConsumer(client, reader, STREAM, TOPIC, GROUP, config, callback);
        }
    }

    private static final class FakeReader implements IggyReaderConsumer.Reader {
        // The delivery thread writes these while a test reads them.
        final List<Checkpoint> commits = new CopyOnWriteArrayList<>();
        final List<CompletableFuture<Void>> stores = new CopyOnWriteArrayList<>();
        final List<Map.Entry<Long, PollingStrategy>> seeks = new ArrayList<>();
        volatile List<Long> partitions = List.of(0L, 1L);
        /** When set, every read returns one of its batches at once. */
        volatile Supplier<PolledMessages> backlog;

        volatile boolean completeStores;
        boolean closed;

        List<Long> committedOffsets() {
            return commits.stream().map(checkpoint -> checkpoint.offset().longValueExact()).toList();
        }

        @Override
        public CompletableFuture<PolledMessages> next() {
            Supplier<PolledMessages> batches = backlog;
            if (batches == null) {
                return new CompletableFuture<>();
            }
            // A short pause bounds what a test delivers. The batch is still there before any wait.
            LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(100));
            return CompletableFuture.completedFuture(batches.get());
        }

        @Override
        public CompletableFuture<Void> commit(Checkpoint checkpoint) {
            commits.add(checkpoint);
            CompletableFuture<Void> store = new CompletableFuture<>();
            stores.add(store);
            if (completeStores) {
                store.complete(null);
            }
            return store;
        }

        @Override
        public CompletableFuture<Void> seek(long partitionId, PollingStrategy start) {
            seeks.add(Map.entry(partitionId, start));
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public List<Long> partitions() {
            return partitions;
        }

        @Override
        public CompletableFuture<Void> closeAsync() {
            closed = true;
            return CompletableFuture.completedFuture(null);
        }
    }
}
