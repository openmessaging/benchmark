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


import io.openmessaging.benchmark.driver.BenchmarkConsumer;
import io.openmessaging.benchmark.driver.ConsumerCallback;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import org.apache.iggy.client.async.reader.PartitionReader;
import org.apache.iggy.client.async.reader.ReadException;
import org.apache.iggy.client.async.tcp.AsyncIggyTcpClient;
import org.apache.iggy.exception.IggyErrorCode;
import org.apache.iggy.identifier.ConsumerId;
import org.apache.iggy.identifier.StreamId;
import org.apache.iggy.identifier.TopicId;
import org.apache.iggy.message.Checkpoint;
import org.apache.iggy.message.Message;
import org.apache.iggy.message.PolledMessages;
import org.apache.iggy.message.PollingStrategy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One consumer group member that reads its partitions with deferred polling, through the SDK {@link
 * PartitionReader}.
 *
 * <p>The reader joins the group, follows the assignment of this member, and reads the owned
 * partitions of one primary with one request. The server holds that request until {@code
 * consumerPollMinCount} messages arrive or {@code consumerPollMaxWaitMs} ends, so a quiet topic
 * costs no empty polls. The reader keeps reads in flight up to its prefetch limits and hands the
 * batches over one at a time. A delivery thread takes each batch and gives its messages to the
 * benchmark.
 *
 * <p>Two offset modes. With {@code consumerAutoCommit: true} the server stores the offset as part
 * of each read. With {@code consumerAutoCommit: false} the delivery thread stores the position
 * after the last delivered message of each partition: after every batch when {@code
 * consumerCommitIntervalMs} is 0, or at most once per interval per partition otherwise, and once on
 * close. A store whose outcome is unknown blocks the offset stores of its partition until {@link
 * UncertainOperations} settles it, as in the immediate consumer.
 */
final class IggyReaderConsumer implements BenchmarkConsumer {

    private static final Logger log = LoggerFactory.getLogger(IggyReaderConsumer.class);

    /**
     * How often the delivery thread looks at the offset stores of every partition: while no batch
     * arrives, and at most this often while batches arrive.
     */
    private static final long COMMIT_WAKE_MILLIS = 1;

    private static final long COMMIT_WAKE_NANOS = TimeUnit.MILLISECONDS.toNanos(COMMIT_WAKE_MILLIS);

    private static final long ERROR_BACKOFF_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

    private static final long CLOSE_TIMEOUT_SECONDS = 30;
    private static final long FAILURES_LOGGED_VERBATIM = 10;

    /**
     * The part of {@link PartitionReader} that this consumer uses. Tests replace the reader with a
     * fake through it, because the SDK class is final.
     */
    interface Reader {
        CompletableFuture<PolledMessages> next();

        CompletableFuture<Void> commit(Checkpoint checkpoint);

        CompletableFuture<Void> seek(long partitionId, PollingStrategy start);

        List<Long> partitions();

        CompletableFuture<Void> closeAsync();

        static Reader of(PartitionReader reader) {
            return new Reader() {
                @Override
                public CompletableFuture<PolledMessages> next() {
                    return reader.next();
                }

                @Override
                public CompletableFuture<Void> commit(Checkpoint checkpoint) {
                    return reader.commit(checkpoint);
                }

                @Override
                public CompletableFuture<Void> seek(long partitionId, PollingStrategy start) {
                    return reader.seek(partitionId, start);
                }

                @Override
                public List<Long> partitions() {
                    return reader.partitions();
                }

                @Override
                public CompletableFuture<Void> closeAsync() {
                    return reader.closeAsync();
                }
            };
        }
    }

    private final AsyncIggyTcpClient client;
    private final Reader reader;
    private final StreamId streamId;
    private final TopicId topicId;
    private final ConsumerId groupId;
    private final boolean storesOffsets;
    private final long commitIntervalNanos;
    private final UncertainOperations uncertainOperations;
    private final ConsumerCallback callback;
    private final Thread deliveryThread;
    private final AtomicBoolean closed = new AtomicBoolean();
    private long readFailures;
    private long commitFailures;

    /** When the delivery thread last ran {@link #maintainCommits} after a batch. */
    private long maintainedNanos = System.nanoTime();

    /**
     * Delivered positions by partition, with {@code consumerAutoCommit: false}. Delivery thread only.
     */
    private final Map<Long, Offsets> offsets = new HashMap<>();

    /** The list of {@link Reader#partitions()} that {@link #ownedSet} holds. Delivery thread only. */
    private List<Long> ownedList;

    /** The current assignment, see {@link #ownedPartitions}. Delivery thread only. */
    private Set<Long> ownedSet = Set.of();

    IggyReaderConsumer(
            AsyncIggyTcpClient client,
            Reader reader,
            StreamId streamId,
            TopicId topicId,
            ConsumerId groupId,
            IggyConfig config,
            ConsumerCallback callback) {
        this.client = client;
        this.reader = reader;
        this.streamId = streamId;
        this.topicId = topicId;
        this.groupId = groupId;
        this.storesOffsets = !config.consumerAutoCommit;
        this.commitIntervalNanos =
                TimeUnit.MILLISECONDS.toNanos(Math.max(0, config.consumerCommitIntervalMs));
        this.uncertainOperations =
                new UncertainOperations(
                        client, config, UncertainOperations.RESOLVE_LATER, System::nanoTime, closed::get);
        this.callback = callback;
        this.deliveryThread =
                new Thread(this::deliveryLoop, "iggy-reader-consumer-" + topicId + "-" + groupId);
        this.deliveryThread.setDaemon(true);
    }

    void start() {
        deliveryThread.start();
    }

    private void deliveryLoop() {
        CompletableFuture<PolledMessages> pending = null;
        while (!closed.get()) {
            try {
                if (pending == null) {
                    pending = reader.next();
                }
                PolledMessages batch;
                if (storesOffsets && hasCommitWork()) {
                    try {
                        batch = pending.get(COMMIT_WAKE_MILLIS, TimeUnit.MILLISECONDS);
                    } catch (TimeoutException idle) {
                        // The read stays pending. A cancelled next() would also keep its batch in
                        // the reader, but waiting on the same future again is cheaper.
                        maintainCommits(false);
                        continue;
                    }
                } else {
                    batch = pending.get();
                }
                pending = null;
                deliver(batch);
                if (storesOffsets) {
                    maintainCommitsIfDue();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (ExecutionException | RuntimeException e) {
                pending = null;
                if (closed.get()) {
                    return;
                }
                onReadFailure(IggyBenchmarkDriver.unwrap(e));
            }
        }
    }

    /**
     * Hands the messages of one batch to the benchmark, then records the position after the last one
     * that went out.
     *
     * @param batch a batch of one partition, never empty
     */
    void deliver(PolledMessages batch) {
        List<Message> messages = batch.messages();
        int delivered = 0;
        for (Message message : messages) {
            if (closed.get()) {
                break;
            }
            // originTimestamp is the producer's wall clock in microseconds.
            callback.messageReceived(
                    message.payload(), message.header().originTimestamp().longValue() / 1_000L);
            delivered++;
        }
        if (!storesOffsets || delivered == 0) {
            return;
        }
        long partition = batch.partitionId();
        Offsets position = offsets.computeIfAbsent(partition, ignored -> new Offsets());
        position.latest = batch.checkpointAt(delivered - 1).orElseThrow();
        // The reader reads the partition again, so it can be this member's once more.
        position.revoked = false;
        maybeCommit(partition, position, false);
    }

    /**
     * Logs a failed read and, when the reader stopped the partition, starts it again. The reader
     * retries every other failure by itself.
     *
     * @param error the failure of {@link Reader#next()}
     */
    void onReadFailure(Throwable error) {
        logReadFailure(error);
        if (!(error instanceof ReadException failure) || failure.partitionId().isEmpty()) {
            return;
        }
        long partition = failure.partitionId().getAsLong();
        PollingStrategy resume;
        if (failure.skip().isPresent()) {
            // A message that does not decode stops its partition until a seek past it.
            resume = failure.skip().get();
        } else if (stopsPartition(failure)) {
            // The position is gone or the server kept refusing it.
            resume = resumeAfterStop(partition, failure);
        } else {
            return;
        }
        log.warn(
                "Consumer group {} on {}/{}: partition {} stopped, reading on from {}",
                groupId,
                streamId,
                topicId,
                partition,
                resume);
        try {
            reader
                    .seek(partition, resume)
                    .whenComplete(
                            (ignored, seekError) -> {
                                if (seekError != null && !closed.get()) {
                                    log.warn(
                                            "Consumer group {} on {}/{}: seek of partition {} failed: {}",
                                            groupId,
                                            streamId,
                                            topicId,
                                            partition,
                                            IggyBenchmarkDriver.unwrap(seekError).toString());
                                }
                            });
        } catch (RuntimeException seekError) {
            log.warn("Seek of partition {} failed: {}", partition, seekError.toString());
        }
    }

    /**
     * Whether the reader stopped the partition of the failure. It reports a reassigned partition and
     * the replay of a lost read without a stop, and stops the partition for every other error of it.
     *
     * @param failure a failure that names its partition
     * @return true when the partition reads nothing until a seek
     */
    private static boolean stopsPartition(ReadException failure) {
        OptionalLong code = failure.errorCode();
        return code.isEmpty()
                || (code.getAsLong() != IggyErrorCode.CONSUMER_GROUP_PARTITION_NOT_OWNED.getCode()
                        && code.getAsLong() != IggyErrorCode.FETCH_PROGRESS_UNCERTAIN.getCode());
    }

    /**
     * Where a stopped partition reads on. With {@code consumerAutoCommit: false} the stored offset
     * can lag the delivered position by the store in flight, by {@code consumerCommitIntervalMs} or
     * by an uncertain store. Thus the partition reads on after its last delivered message. It reads
     * on from the stored offset in three cases: with auto-commit, because the server stored every
     * delivered read; after a lost history, because its offsets mean nothing now; and when this
     * member delivered nothing of the partition since it got the partition. A position from an
     * earlier assignment carries an old owner generation. The server refuses it, and the reader then
     * starts from the stored offset.
     *
     * @param partition the stopped partition
     * @param failure the failure that stopped it
     * @return the position to seek to
     */
    private PollingStrategy resumeAfterStop(long partition, ReadException failure) {
        Offsets position = offsets.get(partition);
        OptionalLong code = failure.errorCode();
        boolean historyGone =
                code.isPresent() && code.getAsLong() == IggyErrorCode.HISTORY_UNAVAILABLE.getCode();
        if (!storesOffsets
                || position == null
                || position.latest == null
                || position.revoked
                || historyGone) {
            return PollingStrategy.next();
        }
        return position.latest.next();
    }

    /**
     * Runs {@link #maintainCommits} at most once per {@code COMMIT_WAKE_MILLIS}. Under a backlog
     * every wait returns a batch, so this is where a partition without a batch stores its position,
     * as in the immediate consumer.
     */
    private void maintainCommitsIfDue() {
        long now = System.nanoTime();
        if (now - maintainedNanos - COMMIT_WAKE_NANOS >= 0) {
            maintainedNanos = now;
            maintainCommits(false);
        }
    }

    private boolean hasCommitWork() {
        for (Offsets position : offsets.values()) {
            if (position.commit != null
                    || position.blocker != null
                    || (position.dirty() && !position.revoked)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Completes the finished stores and sends the stores that became due. Drops the positions of
     * partitions that left the assignment once nothing of them is in flight.
     *
     * @param force true ignores {@code consumerCommitIntervalMs}
     */
    void maintainCommits(boolean force) {
        Set<Long> owned = ownedPartitions();
        Iterator<Map.Entry<Long, Offsets>> entries = offsets.entrySet().iterator();
        while (entries.hasNext()) {
            Map.Entry<Long, Offsets> entry = entries.next();
            Offsets position = entry.getValue();
            if (owned.contains(entry.getKey()) && !position.revoked) {
                maybeCommit(entry.getKey(), position, force);
                continue;
            }
            completeCommit(entry.getKey(), position);
            if (position.commit == null && (position.blocker == null || position.blocker.isDone())) {
                // The new owner reads on from the last stored offset of this member.
                entries.remove();
            }
        }
    }

    /**
     * The partitions of the current assignment, as a set. {@link #maintainCommits} looks up every
     * position in it, up to once per {@code COMMIT_WAKE_MILLIS}. A lookup in the list costs O(P), so
     * with the list one pass over P positions costs O(P^2).
     *
     * <p>The SDK reader publishes a new immutable list only when the assignment changes: {@code
     * PartitionReader.assign} calls {@code publishPartitions()} inside {@code if (changed)}
     * (PartitionReader.java:1266-1268 at java-sdk-0.10.0), and {@code start} calls it once for a
     * standalone reader (:354). Between changes, {@code partitions()} returns the same instance, so
     * the set is built again once per rebalance. If a reader returns a new list on every call, the
     * set is built again on every call. The result stays correct.
     *
     * @return the partitions that the reader reads now
     */
    private Set<Long> ownedPartitions() {
        List<Long> current = reader.partitions();
        if (current != ownedList) {
            ownedSet = new HashSet<>(current);
            ownedList = current;
        }
        return ownedSet;
    }

    private void maybeCommit(long partition, Offsets position, boolean force) {
        completeCommit(partition, position);
        if (position.blocker != null) {
            if (!position.blocker.isDone()) {
                return;
            }
            // The lane is open again and the position stayed dirty, so the store below sends the
            // latest checkpoint at once. The backoff only spaced the stores before the settle.
            position.blocker = null;
            position.commitEligibleNanos = System.nanoTime();
        }
        long now = System.nanoTime();
        if (position.commit != null
                || position.revoked
                || !position.dirty()
                || now - position.commitEligibleNanos < 0
                || (!force
                        && commitIntervalNanos > 0
                        && position.acknowledged != null
                        && now - position.lastCommitNanos < commitIntervalNanos)) {
            return;
        }
        position.committing = position.latest;
        position.lastCommitNanos = now;
        try {
            position.commit = reader.commit(position.committing);
        } catch (RuntimeException error) {
            position.commit = CompletableFuture.failedFuture(error);
        }
        completeCommit(partition, position);
    }

    private void completeCommit(long partition, Offsets position) {
        CompletableFuture<Void> commit = position.commit;
        if (commit == null || !commit.isDone()) {
            return;
        }
        position.commit = null;
        try {
            commit.join();
            position.acknowledged = position.committing;
        } catch (CompletionException | CancellationException error) {
            Throwable cause = IggyBenchmarkDriver.unwrap(error);
            if (IggyBenchmarkDriver.isNotOwned(cause) || !ownedPartitions().contains(partition)) {
                // Another member owns the partition now, so this member's offset is refused for good.
                position.revoked = true;
                log.warn(
                        "Consumer group {} on {}/{}: partition {} was reassigned before offset {} was"
                                + " stored; the new owner replays from the last stored offset",
                        groupId,
                        streamId,
                        topicId,
                        partition,
                        position.committing.offset());
                // A store whose outcome is unknown still blocks the lanes of the partition on this
                // connection, and the next read of the partition needs them. maintainCommits keeps
                // the position until the settle ends.
                settleBlocker(partition, position, cause);
                return;
            }
            position.commitEligibleNanos = System.nanoTime() + ERROR_BACKOFF_NANOS;
            logCommitFailure(partition, position.committing, cause);
            settleBlocker(partition, position, cause);
        }
    }

    /**
     * Starts to settle the operation that blocks the offset stores of the partition, when the failure
     * names one. No store goes out until it is settled, because the SDK would refuse it with {@code
     * LANE_BLOCKED}.
     *
     * @param partition the partition of the position
     * @param position the position whose store failed
     * @param error the failure of the store
     */
    private void settleBlocker(long partition, Offsets position, Throwable error) {
        OptionalLong operation = UncertainOperations.blockingOperation(error);
        if (operation.isEmpty() || position.blocker != null) {
            return;
        }
        long operationId = operation.getAsLong();
        long started = System.nanoTime();
        position.blocker = uncertainOperations.settle(operationId, started);
        position.blocker.whenComplete(
                (ignored, settled) ->
                        log.warn(
                                "Consumer group {} on {}/{}: offset store operation {} of partition {} {} after"
                                        + " {} ms",
                                groupId,
                                streamId,
                                topicId,
                                Long.toUnsignedString(operationId),
                                partition,
                                settled == null ? "committed" : "ended with " + IggyBenchmarkDriver.unwrap(settled),
                                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)));
    }

    /**
     * Stores the latest delivered position of every owned partition and waits until each store is
     * done, or the deadline passes.
     *
     * @param deadline {@link System#nanoTime()} reading after which the wait gives up
     * @return true when every position is stored
     */
    private boolean settleCommits(long deadline) {
        while (true) {
            maintainCommits(true);
            List<Long> unsettled = unsettledPartitions();
            if (unsettled.isEmpty()) {
                return true;
            }
            if (Thread.currentThread().isInterrupted() || System.nanoTime() - deadline >= 0) {
                return false;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(COMMIT_WAKE_MILLIS));
        }
    }

    private List<Long> unsettledPartitions() {
        List<Long> partitions = new ArrayList<>();
        offsets.forEach(
                (partition, position) -> {
                    if (position.commit != null || (position.dirty() && !position.revoked)) {
                        partitions.add(partition);
                    }
                });
        return partitions;
    }

    private void logReadFailure(Throwable error) {
        long failures = ++readFailures;
        if (failures <= FAILURES_LOGGED_VERBATIM || failures % 1000 == 0) {
            log.warn(
                    "Read failed for {}/{} group {} ({} failures so far): {}",
                    streamId,
                    topicId,
                    groupId,
                    failures,
                    error.toString());
        }
    }

    private void logCommitFailure(long partition, Checkpoint checkpoint, Throwable error) {
        long failures = ++commitFailures;
        if (failures <= FAILURES_LOGGED_VERBATIM || failures % 1000 == 0) {
            log.warn(
                    "Storing offset {} of {}/{} partition {} for group {} failed ({} failures so far): {}",
                    checkpoint.offset(),
                    streamId,
                    topicId,
                    partition,
                    groupId,
                    failures,
                    error.toString());
        }
    }

    @Override
    public void close() throws Exception {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        deliveryThread.interrupt();
        try {
            deliveryThread.join(TimeUnit.SECONDS.toMillis(CLOSE_TIMEOUT_SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (storesOffsets) {
            if (deliveryThread.isAlive()) {
                // The delivery thread owns the positions and still changes them.
                log.warn(
                        "Consumer group {} on {}/{}: delivery thread did not stop, skipping the final"
                                + " offset store",
                        groupId,
                        streamId,
                        topicId);
            } else {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CLOSE_TIMEOUT_SECONDS);
                if (!settleCommits(deadline)) {
                    log.warn(
                            "Consumer group {} on {}/{}: the final offset store of partitions {} did not"
                                    + " complete; the next run replays from the last stored offset",
                            groupId,
                            streamId,
                            topicId,
                            unsettledPartitions());
                }
            }
        }
        // Cancels the reads in flight and leaves the group. With auto-commit it also moves the offset
        // of a partition with undelivered batches back to the end of the last batch that the reader
        // handed over. A close in the middle of that batch leaves the rest behind that offset.
        IggyBenchmarkDriver.awaitQuietly(reader.closeAsync(), "closing the reader of group " + groupId);
        IggyBenchmarkDriver.awaitQuietly(client.close(), "closing consumer connection of " + groupId);
    }

    /** The delivered and the stored position of one partition. Delivery thread only. */
    private static final class Offsets {
        /** After the last message that the benchmark received. */
        Checkpoint latest;

        /** The checkpoint of the store in flight, or of the last one sent. */
        Checkpoint committing;

        /** The last checkpoint that a store acknowledged. */
        Checkpoint acknowledged;

        CompletableFuture<Void> commit;
        long lastCommitNanos;

        /** Always a {@link System#nanoTime()} reading: that clock's origin is arbitrary. */
        long commitEligibleNanos = System.nanoTime();

        /**
         * Set while the operation that blocks this partition's offset stores is settled, see {@link
         * UncertainOperations}. No store goes out until it is done.
         */
        CompletableFuture<Void> blocker;

        /** Set when the server refused the offset because another member owns the partition. */
        boolean revoked;

        boolean dirty() {
            return latest != null && latest != acknowledged;
        }
    }
}
