# Apache Iggy driver

Runs the OpenMessaging Benchmark against [Apache Iggy](https://iggy.apache.org/) over the TCP
transport, through the Java SDK (`org.apache.iggy:iggy`).

This driver was created by [LaserData, Inc.](https://laserdata.com) The latest version is in the
[LaserData fork](https://github.com/laserdata/openmessaging-benchmark/tree/master/driver-iggy).

## Requirements

* JDK 17 and Maven 3.8+
* `iggy-server` 0.10.0. The module depends on the SDK `0.10.0`, which Maven resolves from Maven
  Central. A server 0.9.0 or older cannot serve that SDK. Deferred polling, the default consumer
  mode, needs the grouped deferred fetches of apache/iggy#4683, which server 0.10.0 includes.

## Running against a local server

1. Start the server on a fresh data directory with the default root credentials (`iggy` / `iggy`).
   Without `--with-default-root-credentials`, a fresh data directory gets a random root password.

   ```
   iggy-server --fresh --with-default-root-credentials
   ```
2. Build the distribution from the repository root. At the current upstream master,
   `benchmark-framework` fails its own spotless and spotbugs checks. Thus the command skips both
   checks for the whole build. `driver-iggy` passes them on its own (`mvn -pl driver-iggy verify`).
   Always build with `clean`. Without it, Maven can keep an old shaded driver jar, and the archive
   then mixes classes of two SDK versions.

   ```
   mvn -DskipTests -Dspotless.check.skip=true -Dspotbugs.skip=true clean install
   ```
3. Unpack the tarball and run the one-minute smoke workload. If you give no `--workers` and the
   working directory has no `workers.yaml`, the benchmark runs one in-process worker.

   ```
   tar xzf package/target/openmessaging-benchmark-0.0.1-SNAPSHOT-bin.tar.gz
   cd openmessaging-benchmark-0.0.1-SNAPSHOT
   bin/benchmark --drivers driver-iggy/iggy-cluster.yaml driver-iggy/smoke-workload.yaml
   ```
4. Copy a workload of the [benchmark suite](#benchmark-suite) into `workloads/iggy`, then run it
   with both durabilities and render the charts. `bin/benchmark` exits 0 also for a failed run.
   Make sure that the `publishLatency*` and `endToEndLatency*` series in the result JSON are not
   zero.

   ```
   bin/benchmark --drivers driver-iggy/iggy-cluster.yaml,driver-iggy/iggy-cluster-persisted.yaml \
       workloads/iggy/omb-pp-12-50.yaml
   bin/create_charts.py *.json
   ```

For a cluster, list every node in `hosts` of the driver file. To run producers and consumers on
other hosts, start `bin/benchmark-worker` on each host and give their addresses to `bin/benchmark`
with `--workers` or `--workers-file`.

## Driver files

The driver ships two configurations. They differ only in the topic durability:

* `iggy-cluster.yaml` (`name: Iggy`) keeps the server default, `replicated`. The server acknowledges
  a publish after the replication quorum commits the batch.
* `iggy-cluster-persisted.yaml` (`name: Iggy-persisted`) sets `persisted`. The acknowledgement also
  waits until the batch is on stable storage on that quorum.

Both files read with deferred polls, the driver default. Both set `hosts` to `127.0.0.1:8090`. They
also change these driver defaults:

* `requestTimeoutMs: 10000`, so a dropped request fails inside a run of a few minutes.
* `producerBatchSize: 10000`, so the 1 MiB byte bound closes most batches, as `batch.size=1048576`
  does for a Kafka producer. With 100 B messages, the count bound still closes a batch first.
* `producerMaxInFlightBatches: 5` and `producerMaxPendingBytes: 6291456`: five batches in flight and
  a 6 MiB byte budget per producer, as a Kafka producer with five requests in flight and
  `buffer.memory=6291456` has.
* `consumerAutoCommit: false` with `consumerCommitIntervalMs: 1000`, so every consumer stores the
  offset of a partition at most once per second.

The comments in `iggy-cluster.yaml` explain each value. OMB writes `name` into the result file name
and into the result. If you change a value, also change `name`, so that your results do not mix with
the results of the shipped configuration.

## Benchmark suite

[`workloads/iggy`](https://github.com/laserdata/openmessaging-benchmark/tree/master/workloads/iggy) in the LaserData fork holds the 25
workloads of the Iggy benchmark suite.
The suite runs every workload with `iggy-cluster.yaml`, and 15 of them also with
`iggy-cluster-persisted.yaml`. The [Iggy benchmark dashboard](https://benchmarks.iggy.apache.org/omb)
shows the published runs. Each run there
has a `setup.toml` file. It records the server and client machines, the kernel parameters of the
server nodes, the Iggy build and the OMB build.

## Configuration

The keys marked "Deferred" apply only to `consumerPollMode: deferred`. The keys marked "Immediate"
apply only to `consumerPollMode: immediate`.

|                Key                |       Default       |                                                                     Meaning                                                                     |
|-----------------------------------|---------------------|-------------------------------------------------------------------------------------------------------------------------------------------------|
| `host`, `port`                    | `127.0.0.1`, `8090` | TCP listener of the server                                                                                                                      |
| `hosts`                           | `[]`                | Bootstrap list of `host:port`, tried round-robin with fall-through. Overrides `host` and `port`                                                 |
| `username`, `password`            | `iggy`, `iggy`      | Credentials every connection logs in with                                                                                                       |
| `tls`                             | `false`             | TLS on every connection. Must match `[tcp.tls] enabled` of the server. See [TLS](#tls)                                                          |
| `tlsCertificate`                  | `""`                | PEM CA or server certificate that `tls` trusts. Empty = JVM trust store. Each worker reads the path                                             |
| `ioThreads`                       | `min(8, cores)`     | Netty event loop threads shared by every connection of the worker. `0` = one loop per connection                                                |
| `connectionTimeoutMs`             | `3000`              | Dial timeout of every connection                                                                                                                |
| `requestTimeoutMs`                | `30000`             | Time a request can wait for its reply. Bounds how late a dropped request fails                                                                  |
| `retryPolicy`                     | `default`           | Redial after a lost connection: `default` (12 attempts 5 s apart), `none`, `exponential`, `fixed`                                               |
| `retryMaxRetries`, `retryDelayMs` | `12`, `5000`        | Attempts and delay for `retryPolicy: fixed`                                                                                                     |
| `uncertainOperationPolicy`        | `resolve`           | Sent batch or offset store with an unknown outcome, which blocks its partition: `resolve` replays it until proved, `abandon` fails it           |
| `uncertainOperationTimeoutMs`     | `120000`            | Time `resolve` replays one operation before it abandons it. `0` = until close. The default of Kafka's `delivery.timeout.ms`                     |
| `pendingOperations`               | `0`                 | Mutations one connection keeps active or retained for a replay. A send waits for a free slot. `0` = SDK default (256)                           |
| `pendingOperationBytes`           | `0`                 | Bytes of those mutations. `0` = SDK default (64 MiB)                                                                                            |
| `streamName`                      | `omb`               | Stream that holds the benchmark topics. The driver creates a missing stream                                                                     |
| `topicOptions`                    | `{}`                | Options passed at CreateTopic, keyed by server option name, values as strings                                                                   |
| `replicationFactor`               | `0`                 | Replicas of each partition of a created topic (`replication_factor`). `0` = server default. Do not also set it in `topicOptions`                |
| `deleteTopicsOnClose`             | `true`              | `true`: at close, the driver deletes the topics that the run created. `false` keeps them and their data                                         |
| `producerBatchSize`               | `1000`              | A batch is full at this many messages                                                                                                           |
| `producerBatchBytes`              | `1048576`           | A batch is full at this many payload bytes                                                                                                      |
| `producerLingerMs`                | `1`                 | Time in milliseconds from the first message until a batch becomes ready to send. A blocked batch can keep filling                               |
| `producerMaxInFlightBatches`      | `16`                | Maximum batch requests that wait for replies per producer. Ready batches can queue behind this limit. `0` disables it                           |
| `producerMaxPendingBytes`         | `-1`                | Accepted bytes before `sendAsync` blocks. A negative value derives a full charged-batch budget from the batch limits. `0` disables backpressure |
| `producerFlushThreads`            | `min(4, cores)`     | Threads shared by the worker's producers for encoding and submitting ready batches                                                              |
| `consumerPollSize`                | `1000`              | Maximum number of messages one poll asks for                                                                                                    |
| `consumerPollMode`                | `deferred`          | `deferred`: the SDK partition reader, whose reads the server holds until messages arrive. `immediate`: the driver's own poll loop               |
| `consumerPollMaxWaitMs`           | `5000`              | Deferred: longest time the server holds a read with fewer than `consumerPollMinCount` messages. `0` answers at once. Server limit 30 s          |
| `consumerPollMinCount`            | `1`                 | Deferred: messages that end the wait of a read. `1` gives the lowest end-to-end latency                                                         |
| `consumerPollMaxBytes`            | `1048576`           | Deferred: largest reply body of one read, shared by the partitions of the read                                                                  |
| `consumerPrefetchMessages`        | `0`                 | Deferred: messages in reads in flight and in batches not yet delivered. `0` = SDK default, the larger of 16000 and `consumerPollSize`           |
| `consumerPrefetchBytes`           | `16777216`          | Deferred: bytes in reads in flight and in batches not yet delivered. At least `consumerPollMaxBytes`                                            |
| `consumerRetryIntervalMs`         | `1000`              | Deferred: pause before the reader sends a refused or failed read again                                                                          |
| `consumerPollConcurrency`         | `1`                 | Immediate: concurrent partition polls with `consumerAutoCommit: false`. Server-cursor polling (auto-commit) is always serial and ignores it     |
| `consumerAutoCommit`              | `true`              | `true`: the server stores the group offset as part of every read. `false`: the consumer stores the offset of each partition itself              |
| `consumerCommitIntervalMs`        | `0`                 | With `consumerAutoCommit: false`, the shortest time between two offset stores of one partition. `0` stores after every non-empty read           |

Unknown keys fail the run at start-up (the framework's `name` and `driverClass` are allowed). Thus
a misspelled key cannot silently run with the default. Invalid deferred values, for example a
`consumerPollMinCount` above `consumerPollSize`, also fail the run at start-up.

## TLS

TLS is off by default. Without it, every connection sends `username` and `password` in clear text.
`tls: true` encrypts every connection of the driver, also the links that the SDK opens to the other
replicas of a cluster.

1. Start the server with TLS on the TCP listener. From the root of the Iggy repository, the
   development certificate in `core/certs` works:

   ```
   IGGY_TCP_TLS_ENABLED=true IGGY_TCP_TLS_CERT_FILE=core/certs/iggy_cert.pem \
       IGGY_TCP_TLS_KEY_FILE=core/certs/iggy_key.pem \
       iggy-server --fresh --with-default-root-credentials
   ```
2. Set `tls: true`, `host: localhost` and `tlsCertificate: <absolute path>/core/certs/iggy_ca_cert.pem`.

The client checks the server certificate against the host that it dials (the netty 4.2 default).
The SDK has no option to change that name. Thus a host must match a subject alternative name of the
certificate, and an IP address needs an IP SAN. The development certificate covers `DNS:localhost`
only, so `host: 127.0.0.1` fails the handshake. In a cluster, the SDK dials every node at its
`cluster.nodes[].ip` in the server's `config.toml`. Thus the certificate of each node must also
match that address.

`tlsCertificate` is the PEM file of the CA certificate, or of the server certificate, that the
client trusts. If it is empty, the trust store of the JVM applies. It is not a client certificate.
The workers get the content of the driver yaml, not its files. Thus every worker reads the path on
its own host. Use an absolute path, and copy the file to every worker. If `tlsCertificate` is set
without `tls: true`, or the file holds no certificate, the run fails at start-up. The start-up log
shows `tls=...`. TLS costs throughput and latency, so compare TLS results only with TLS results.

## How the driver maps the benchmark onto Iggy

* One admin connection creates the stream and the topics. Topics get `CompressionAlgorithm.None`,
  no message expiry and no size limit. All other options come from `topicOptions` and
  `replicationFactor`. Without them, the server defaults apply (`durability = replicated`,
  `consumer_offset_durability = replicated`, `messages_required_to_save = 1024`,
  `size_of_messages_required_to_save = 1 MiB`, `segment_size = 1 GiB`). The driver logs the
  requested and the effective options next to "Created topic". At close, the driver deletes the
  topics that the run created, so repeated runs do not fill the disk. `deleteTopicsOnClose: false`
  keeps them.
* Durability cells. `iggy-cluster-persisted.yaml` sets `durability: "persisted"`. Then every publish
  acknowledgement waits until the batch is on stable storage at the replication quorum. On one
  node, that is the local fsync. The default `replicated` acknowledges after the quorum commit,
  without a stable-storage barrier. On one node, that is before the data reaches disk.
  `messages_required_to_save` and `size_of_messages_required_to_save` only schedule ordinary
  segment writes. They do not change what an acknowledgement means.
  `consumer_offset_durability: "persisted"` does the same for explicit offset stores
  (`consumerAutoCommit: false`). Offsets stored with the poll stay asynchronous. Write both values
  in lowercase. The values go over the wire as strings. The server parses them like
  the values of `iggy topic create --set key=value`, so `segment_size: "128MiB"` also works. A key
  or a value that the server refuses fails the run at topic creation.
* Every producer owns one connection. `sendAsync` stamps `originTimestamp` with the current wall
  clock in microseconds and buffers the message. The producer sends a full, a byte-limited or a
  lingered batch as one `sendMessages` call. Messages without a key rotate across partitions once
  per batch. A keyed message goes to the partition `xxh32(key) % partitions`, the mapping that
  `Partitioning.messagesKey` uses. Both paths send with `Partitioning.partitionId`. A message
  future completes after the server acknowledges its batch. The acknowledgement means that the
  replication quorum committed the batch and that consumers can read it. With
  `durability: persisted`, the batch is also on stable storage on that quorum.
* Backpressure limits how much data the producer accepts before replies arrive. If the next
  message exceeds `producerMaxPendingBytes`, the producer blocks the load thread. The budget counts
  payloads and message headers in open, queued and sent batches. It is the bound on accepted data.
  `producerMaxInFlightBatches` only limits the requests that wait for replies, and ready batches
  can queue behind that limit. The default derived budget covers 16 configured payload budgets plus
  up to 1000 headers per batch (about 16.7 MiB per producer). A resolved byte budget of 0 has no
  bound and logs a warning.
* The linger timer marks a batch as ready to send `producerLingerMs` after its first message. If
  sending is blocked, the batch accepts more messages up to its message or byte limit. After the
  sender takes the batch, new messages go into a new batch. If a send slot is free, the sender can
  send a partial batch after its deadline.
* Every consumer owns one connection. The consumers of one subscription form one Iggy consumer
  group named after the subscription, so every subscription receives every message. End-to-end
  latency is `now - originTimestamp / 1000` in milliseconds.
* Deferred polling (`consumerPollMode: deferred`, the default). The consumer reads through the SDK
  `PartitionReader`. The reader joins the group, follows the assignment of the member, and leaves
  the group at close. It groups the owned partitions by their primary and reads each group with
  one request. The server holds that request until `consumerPollMinCount` messages arrive or
  `consumerPollMaxWaitMs` ends. Thus a quiet partition costs no empty polls, and a new message goes
  out with the reply to a read that already waits. The reader keeps reads in flight up to
  `consumerPrefetchMessages` and `consumerPrefetchBytes`. It reads a busy partition last in the
  next read, so the busy partition does not starve the others. A delivery thread takes the batches
  from the reader one at a time and gives their messages to the benchmark.
  * With `consumerAutoCommit: true`, the server stores the offset as part of each read
    (`CommitPolicy.onRead()`). The reader then reads only while the delivery thread waits for a
    batch. When the reader hands a batch over, it counts the batch as delivered. At close, it moves
    the offset of a partition with undelivered batches back to the end of the last batch that it
    handed over. The delivery thread stops at close, also in the middle of a batch. Thus the rest of
    that batch stays behind the stored offset. Each run uses new subscription names, so no later
    run reads these messages. After a read with a lost reply, the reader reads the stored messages
    again.
  * With `consumerAutoCommit: false`, the reader stores nothing (`CommitPolicy.manual()`). After
    each batch, the delivery thread stores the position after the last delivered message with
    `PartitionReader.commit`. It sends at most one store per partition at a time, and at most one
    per `consumerCommitIntervalMs`. At close, it stores the latest position of every partition. A
    partition can move to another member before its last store. The new owner then replays from
    the last stored offset.
  * The reader stops a partition after a message that does not decode, after a lost history, and
    after six refusals in a row. The consumer then logs the failure and starts the partition
    again. After a message that does not decode, it reads on after that message. After a lost
    history, and with `consumerAutoCommit: true`, it reads on from the stored offset. With
    `consumerAutoCommit: false`, it reads on after the last delivered message of the partition. If
    it delivered no message of the partition, it reads on from the stored offset.
* Immediate polling (`consumerPollMode: immediate`). The driver runs its own poll thread, and the
  server answers every poll at once, also with no messages.
  * With `consumerAutoCommit: true`, polls use `PollingStrategy.next()` with auto-commit. For each
    poll, the SDK picks the next partition of the member's assignment, and the server stores the
    group offset after the poll. After a partition-count run of empty polls, the consumer backs off.
    A poll whose reply is lost ends with `FETCH_PROGRESS_UNCERTAIN` (14010). The SDK then refuses
    every later poll of that partition with `PARTITION_LANE_BLOCKED` (14009). The SDK cannot replay
    a read. Thus, after either error, the consumer abandons the lost poll at once, with both values
    of `uncertainOperationPolicy`. If the server stored the offset of that poll, its messages are
    not delivered.
  * With `consumerAutoCommit: false`, the consumer reads its assignment with the
    sync-consumer-group command, which the server answers for the calling connection. It reads the
    assignment again every 5 s, after a poll failure, and after a fenced poll. A fenced poll is an
    empty poll with the re-sync sentinel as partition ID. The server sends it while a rebalance
    moves the partition. The consumer keeps a cursor per owned partition and polls each partition
    by explicit offset, with up to `consumerPollConcurrency` requests in flight. It stores the
    offset itself, at most once per `consumerCommitIntervalMs` per partition and once at close. A
    fresh cursor starts after the stored offset of the group, or at 0. The server can refuse the
    offset of a revoked partition as not owned. The consumer then drops that cursor. It also drops
    a cursor whose store does not settle within 10 s. The next owner then replays from the last
    stored offset. Each empty partition backs off on its own.

## Notes

* The distribution ships only `netty-all` 4.1 and strips every individual netty module from
  `lib/`. Thus the driver jar contains the SDK and its runtime dependencies (netty 4.2, Jackson 3,
  httpclient5, commons-lang3, hash4j), shaded and relocated. The shade plugin also relocates the
  netty system property names. Thus `bin/benchmark-worker` sets
  `-Dio.openmessaging.benchmark.driver.iggy.shaded.io.netty.tryReflectionSetAccessible=true` next
  to the plain and the Pulsar-shaded variants.
* All connections of one worker share one netty event loop group of `ioThreads` loops (SDK
  `eventLoopGroup(...)`). The loops only do socket I/O and frame decoding. Producing runs on the
  worker's load threads. Every immediate consumer has its own poll thread, and every deferred
  consumer has a delivery thread and the thread of its reader. Completion callbacks run on the
  shared loops and never block. `sendAsync` applies the byte budget on the load thread. The flush
  pool takes free in-flight permits and submits ready batches. The linger thread only marks expired
  batches as ready. `ioThreads: 0` gives every connection its own single-thread loop, the SDK
  default. The driver then sets a quiet period of 0 (`shutdownQuietPeriod`). Thus a close does not
  wait for Netty's 2 s quiet period, once per connection.
* In a cluster, the SDK keeps one connection per replica and sends each partition request to the
  primary of the partition. The server spreads the partition primaries across the replicas
  (apache/iggy#4619), so the client load spreads with them. `hosts` gives start-up resilience
  while a node is down.
* Overloaded partitions drop requests without a reply after their prepare queue is full. The
  client then learns about them only after `requestTimeoutMs`. For runs of a few minutes, a shorter
  value (10 s) shows such failures while the run continues. `retryPolicy` only controls the redial
  after a lost connection. Requests in flight at that moment fail either way.
* A sent batch or offset store without a proved reply ends with `OPERATION_UNCERTAIN` (14006). The
  SDK then keeps the operation. It refuses every later mutation of that partition with
  `LANE_BLOCKED` (14007), until the caller resolves or abandons the operation. With
  `uncertainOperationPolicy: resolve`, the driver replays the operation with its original ID until
  the server proves its outcome. With `abandon`, the driver drops the operation at once and fails
  its batch. With both values, a producer partition opens again after the SDK answers every batch
  that it holds for the partition. Then the batches that waited go out in their original order.
  While a producer partition waits for `resolve`, its uncertain batch keeps its slot of
  `producerMaxInFlightBatches`. The batches that wait keep their bytes of
  `producerMaxPendingBytes`. Thus blocked partitions can slow the other partitions of the producer
  until the outcomes are proved or `uncertainOperationTimeoutMs` ends. The policy covers producer
  batches and the explicit offset stores of both consumer modes. It does not cover a read that
  stores its offset, because the SDK cannot replay a read. The partition reader
  settles its own lost reads (`FETCH_PROGRESS_UNCERTAIN`, 14010). The immediate consumer with
  `consumerAutoCommit: true` abandons its lost reads at once.
* With `consumerAutoCommit: true`, every non-empty read writes the consumer offset. Every offset
  write is a replicated partition-plane request. For fewer offset writes, use
  `consumerAutoCommit: false` with a `consumerCommitIntervalMs` above 0.
* Deferred reads count against server limits. The server refuses a wait above
  `deferred_poll_max_wait` (30 s by default). It parks at most 64 deferred requests per session
  (`deferred_poll_max_pending_per_session`), and the SDK keeps at most 64 in flight per client. A
  deferred consumer with the default prefetch keeps at most 16 reads in flight.
* Joining a group is cooperative with a 30 s rebalancing timeout. With `consumerPerSubscription > 1`,
  late joiners get partitions only after the owner drains them or after the timeout. Expect a
  start-up transient inside the 60 s readiness window.

