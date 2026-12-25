# AMQP 1.0 driver for the Redpanda queues POC

This driver runs OpenMessaging Benchmark workloads against AMQP 1.0 queues on the Redpanda queues POC.

- Each OMB topic is one queue. `createTopic` declares it through the brokers' admin API, with `DeclareQueue`, and ignores its partitions. `validateTopicExists` looks it up with `GetQueue`.
- A producer is a sender link to the queue, and a consumer is a receiver link from it.
- A queue doesn't fan out. A second subscription name on the same queue fails `createConsumer`. More consumers with the same name compete for the queue's messages.
- Keys are ignored, and sends to a partition aren't supported.

`amqp.yaml` is a driver config for a local three-node POC cluster, the one the local check uses. bench-runner renders its own.

## Settings

| Setting | Meaning | Default |
|---|---|---|
| `amqpEndpoints` | every broker's `host:port` for AMQP | from bench-runner |
| `adminEndpoints` | every broker's admin API URL | from bench-runner |
| `topicNamePrefix` | OMB's queue name prefix | `queue` |
| `linksPerConnection` | the most links on one connection, 1–64; each kind of link may use fewer (see below) | 64 |
| `producerWindow` | most unsettled sends per sender link | 16 |
| `producerBufferBytes` | message bytes a worker holds past the window before `sendAsync` blocks | 0, which means an eighth of the JVM's max heap |
| `consumerCredit` | credit kept on each receiver link | 32 |
| `declareConcurrency` | `DeclareQueue` calls in flight | 16 |
| `closeTimeoutMs` | how long the driver's `close` waits, in all, before it drops the connections: for the brokers to settle the sends that went out and to answer its detaches, in at most half of it, then to answer its connection closes | 60000 |
| `drainIdleMs` | at a run's end, how long a worker's consumers must go without a delivery before they detach (see [the delivery check](#the-delivery-check)) | 5000 |
| `drainTimeoutMs` | at a run's end, the most a worker waits for its consumers to go quiet, on top of `closeTimeoutMs`: 0, which turns the drain off, or at least `drainIdleMs`. With `closeTimeoutMs`, it must leave OMB's stop-all inside its 300 s timeout | 60000 |

- **The buffer** is shared by all of a worker's producers. A message waiting there takes its encoded size plus 512 bytes, for the objects that hold it. So publish latency includes the time a message waits in the client, as Kafka's does, and publish delay rises only once the buffer is full.
- **Closed producers:** a send after a producer's `close` throws `IllegalStateException`, as Kafka's producer does. When a run stops, an OMB producer thread can be part way through its producers as they close. Such a thread logs the exception once, as `Got error`, and stops.
- **Sends in flight at a run's end:** OMB closes the producers 100 ms after it stops sending. A closed producer sends nothing more, and its link detaches only once the broker has settled every send that went out, within the first half of `closeTimeoutMs`; sends still unsettled then fail with `link closed: connection pool closed`, and are in doubt. The sends still waiting in the buffer fail with `IOException: link closed: detached`. OMB logs each one as `Write error on message`, with a stack trace. That comes after OMB has taken the results, so they don't count it.

## The delivery check

The driver checks that a run delivers each message the brokers accepted, however many producers and consumers share a queue, and whichever workers they run on: exactly once, or, from a broker that marks redeliveries, at least once, with the repeats counted.

- Each message's AMQP `message-id` is a UUID: its producer's id, which is random, in the high 64 bits, and the message's sequence number on that producer in the low 64 bits. That's 16 more bytes per message.
- Each worker tallies the messages its producers sent, and how the brokers settled them, and the deliveries its consumers received. A tally is a count and a 64-bit sum of a hash of each message's id, so the tallies of all a run's workers add up. A sum, unlike an exclusive or, can't cancel out a message received twice.
- At a run's end, the first consumer close on a worker waits until the worker's consumers have gone `drainIdleMs` without a delivery, for at most `drainTimeoutMs`. So the consumers receive what the queues still held when the producers stopped. And a producer's link detaches only once the broker has settled every send that went out, so none is left in doubt, unless the brokers take more than half of `closeTimeoutMs` to settle them.

A broker that marks redeliveries, as the POC does by default (`queue_default_mark_redeliveries`), sets `first-acquirer` on each message's first delivery and on no other, and counts in `delivery-count` each earlier delivery that a failure cut off. So the workers also tally the deliveries marked `first-acquirer` on their own, and count the other deliveries whose `delivery-count` is 0. With the marks, the check reads the first deliveries in place of all of them: a queue that delivers at least once may deliver a message again, and such repeats don't count against it.

As its driver closes, each worker logs one line. These two are from a run of the local check, whose first worker has only producers and whose second has only consumers, with a driver from before it tallied first deliveries, so without `firstReceived`, `firstReceivedHash` and `uncountedRepeats`:

```
AMQP delivery check: {"accepted":906553,"acceptedHash":"5956b8fe3f87feff","refused":0,"inDoubt":0,"inDoubtHash":"0000000000000000","received":0,"receivedHash":"0000000000000000","unidentified":0,"drain":"none","drainMs":0}
AMQP delivery check: {"accepted":0,"acceptedHash":"0000000000000000","refused":0,"inDoubt":0,"inDoubtHash":"0000000000000000","received":906553,"receivedHash":"5956b8fe3f87feff","unidentified":0,"drain":"quiet","drainMs":5010}
```

The tallies cover the driver's whole life, warmup included, so they count more messages than OMB's results do.

Add up the lines of all a run's workers, counts as they are and hashes modulo 2^64. If any delivery was marked first (`firstReceived` above 0), read `firstReceived` and `firstReceivedHash` for `received` and `receivedHash` below: then `received` less `firstReceived` is the repeats, and "received twice" means marked first twice. Then:

- `received` and `receivedHash` equal `accepted` and `acceptedHash`: each message the brokers accepted was received exactly once.
- Equal counts but different hashes: some messages were lost, and as many others were received twice, or were in doubt and the brokers did take them.
- `received` short of `accepted`: messages were lost, or were still in the queues, if a worker's drain was `cut-off` or `off`. With the marks, also first deliveries that a lost connection cut off, which come again as repeats.
- `received` over `accepted`: messages were received twice, or were in doubt and the brokers did take them, or were refused and delivered anyway. Without the marks, after a `cut-off` drain, a message delivered to a consumer as it detached can come again to a competing consumer still attached, and count twice.
- `uncountedRepeats`: with the marks, repeats whose `delivery-count` is 0, so whose header counts no earlier delivery. It should be 0, but after a `cut-off` drain, a message released as its consumer detached comes again with no failure counted. Without the marks, it counts every delivery whose `delivery-count` is 0, and means nothing.
- `inDoubt`: sent, but the broker settled them with no outcome, or their link went before it settled them. The broker may have taken them. `received` and `receivedHash` equal to `accepted` plus `inDoubt`, and `acceptedHash` plus `inDoubtHash`, mean it took every one of them, and each message was received once.
- `refused`: settled as rejected, released or modified. The broker didn't take them.
- `unidentified`: deliveries whose message-id isn't a UUID, so isn't one of this driver's. A UUID from elsewhere counts as received.
- `drain`: `quiet`; `cut-off`, when the timeout or an interrupt came first; `off`, with `drainTimeoutMs: 0`; or `none`, on a worker with no consumers. `drainMs` is how long it waited.

The drain can't tell that a queue is empty, only that nothing came for `drainIdleMs`. So a broker that stalls for longer than that at a run's end, or a pause of the client's own, such as a long GC, shows as messages missing after a `quiet` drain.

The local check adds the lines up, and so does bench-runner-web, in a run's summary.

## Broker limits, and links per connection

The driver assumes these limits of the POC's AMQP server (`src/v/amqp/settings.h` and `connection.cc` in the POC):

- At most 64 links on a connection. The 65th attach closes the whole connection with `amqp:resource-limit-exceeded`.
- A `max-frame-size` of 65,536. A message must fit in one frame: at most 65,024 bytes encoded.
- A connection holds at most 1,024 transfers, split evenly over the publisher links attached to it, busy or idle.
- A consumer connection holds at most 2,048 unsettled deliveries, split the same way over its consumer links.
- Publisher credit is a window of `queue_publisher_credit_window` per link, a cluster config: 100 by default, at most 10,000, set without a restart.

So a sender link gets min(`queue_publisher_credit_window`, 1,024 ÷ the sender links on its connection): 16 at 64 links, and 100 at 10 or fewer. A receiver link can use credit up to 2,048 ÷ the receiver links on its connection: 32 at 64 links.

The driver puts sender links and receiver links on separate connections, and caps each kind of connection so that the brokers can grant every link the window or credit it asks for:

- A sender connection holds at most min(`linksPerConnection`, 1,024 ÷ `producerWindow`) links.
- A receiver connection holds at most min(`linksPerConnection`, 2,048 ÷ `consumerCredit`) links.

At the defaults both come to 64. A bigger window or credit costs connections. At 100,000 queues on 8 clients, each of the 4 producer workers holds 25,000 sender links: about 400 connections at a window of 16, and 2,500 at a window of 100. A window above `queue_publisher_credit_window` can't be granted either: its links show as below the window in the credit line below.

`initialize` refuses a `producerWindow` above 1,024 or a `consumerCredit` above 2,048, since no connection can grant them. Links fill a connection before the next one opens, and connections go round robin over the brokers.

Each worker logs what it used:

- at `initialize`: `sender links per connection: <n>, receiver links per connection: <m>`;
- at the first send, the credit the brokers granted its sender links: `sender links: <n>; granted credit min <a>, max <b>; <k> below the window of <w>`. A link below the window means a broker's limits differ from the ones above.

## Startup failures

These fail at once, with the broker's own error, rather than after one of OMB's 300 s timeouts:

- **A missing listener:** `initialize` connects once to every AMQP endpoint, and fails naming each `host:port` it can't reach. `ConnectCheck <driver.yaml>` does the same check on its own: it prints `AMQP reachable on <n> brokers: ...` and exits 0, or exits 1.
- **A refused declare** fails `/create-topics` with the HTTP status and body. A declare the broker answers with 503 or 504, a queue partition with no leader yet say, is retried for 30 s.
- **A refused attach** fails `/create-consumers` or `/create-producers` with the broker's error condition and description.

## The local check

`local-check/run.sh <workload.yaml>` runs one workload against a local three-node POC cluster on this host, with two workers, and checks the result. The cluster, the workers and the benchmark all run in its one process tree, so they share a network even where each command gets a network of its own. It still needs a writable `/tmp`, for `jcmd` and Vert.x's file cache, and a writable bazel output base.

```bash
JAVA_HOME=~/.local/jdk17 mvn clean install -Dlicense.skip=true
driver-amqp/local-check/run.sh driver-amqp/local-check/workload-100.yaml
driver-amqp/local-check/run.sh driver-amqp/local-check/workload-10k.yaml
```

Both workloads give each queue one producer and one consumer, send 1 KiB messages with no backlog, and run a 2-minute test after a 1-minute warmup. `workload-100.yaml` has 100 queues at 5,000 msg/s in all. `workload-10k.yaml` has 10,000 queues at 20,000 msg/s: it times the declares and the attaches, and measures the heap per link.

Its environment:

- `QUEUES_DEMO`: the queues demo worktree, by default `/mnt/brel/worktrees/queues-demo` (branch `redpanda-queues/demo`).
- `CLIENT_CPUS`: the CPUs for the JVMs, away from the brokers', by default `6-11,18-23`.
- `JAVA_HOME`: a JDK with `jcmd`, by default `~/.local/jdk17`.

What it does:

1. Starts the cluster with the demo's own script, `$QUEUES_DEMO/tools/queues-demo/run.sh --cluster-only`, with its `WORK_DIR` in the run's directory. The script builds the demo branch's broker and rpk with bazel. It then starts 3 nodes of 2 cores each, with AMQP on 5672–5674, admin on 9644–9646 and Kafka on 9092–9094. It creates the host topic `queues` (64 partitions, RF 3), sets `queue_topic`, and waits for every partition's leader. If any of its ports is in use, it refuses to start, and so does the check.
2. Sets `redpanda.queue.create.on.attach=false` on `queues`, so that queues come only from declares, as on the cloud.
3. Runs `ConnectCheck` on `amqp.yaml`.
4. Starts two workers, pinned to `CLIENT_CPUS` with 4 GiB heaps: `--port 9095 --stats-port 9097`, and `--port 9096 --stats-port 9098`. With two workers, OMB makes 9095 the producer worker, and 9096 the consumer worker.
5. Sends each worker a `POST /stop-all`, then takes its heap baseline: `jcmd <pid> GC.run`, then `GC.heap_info`. OMB's 8 latency recorders each allocate a second histogram at their first reset, 92 MiB in all. The benchmark resets them with a stop-all of its own before it starts, so without the first stop-all they would count as growth.
6. Runs the benchmark, with `amqp.yaml` as the driver config. It takes each worker's heap reading again once the worker logs `Created N producers` or `Created N consumers`.
7. Stops its JVMs with SIGTERM, then the demo script with SIGINT, as Ctrl-C does. The demo script's own trap stops the cluster. The check then makes sure nothing of its cluster is left: it kills any process it recorded at `cluster ready` that is still up, reports any other process in the cluster's session or with `WORK_DIR` on its command line, and reports any of the cluster's ports or 9095–9098 still listening. It does all this on every exit, a failed start or Ctrl-C included.

It writes everything to a new directory under `$TMPDIR/amqp-local-check/`, and prints its path:

- `result.json`, OMB's result;
- `benchmark.log`, `worker-9095.log`, `worker-9096.log`, `demo.log` and `run.log`;
- `heap-<port>-before.txt` and `heap-<port>-after.txt`, jcmd's output;
- `demo-work/`, the demo script's `WORK_DIR`, with the cluster's data and logs;
- `cluster.pids`, the cluster's processes at `cluster ready`;
- `summary.txt`: the build, the declare and attach times, the heap per link, the test phase's rates, errors and latencies, the delivery check's sum, the warnings and errors in the logs, the checks, and the cleanup.

It exits 0 if the benchmark finished, met every check, and left nothing running. The checks:

- every period reports 0 publish errors, and 0 consume errors. The fork's period lines carry no error count, so the check reads `publishFailed` and `consumeFailed` in `result.json`;
- `publishLatency99pct` and `endToEndLatency99pct` are non-empty;
- the messages consumed are within 1% of those sent;
- each worker logged one delivery check line, and their sum shows messages accepted, each received exactly once, with none in doubt and no delivery unidentified. With a broker that marks redeliveries, it's each message's first delivery that must come exactly once, and every repeat must have a `delivery-count` (see [the delivery check](#the-delivery-check)).

The heap per link is a worker's heap growth ÷ the links it holds. Three things to know when reading it:

- It's heap only. Netty's direct buffers aren't in it.
- It includes the driver's own fixed cost, which doesn't depend on the links. At 100 links that is most of the growth.
- OMB probes the producers, with one 24-byte message each, as soon as they're attached, and starts the load once every probe message has arrived. So either worker's second reading may include probe messages in flight.

## Measured numbers

These come from `run.sh`, three times for each workload, on 2026-12-21:

- **Broker:** `redpanda-queues/demo` at `9221d123df5d`, as the demo script builds it (`bazel run --config=release`): 3 brokers of 2 cores each, on CPUs 0–5.
- **Clients:** OMB `amqp` at `3bf9ccf` with this local check, on Temurin 17.0.20 with G1 and 4 GiB heaps, on CPUs 6–11 and 18–23.
- **Host:** one Ryzen 9 7900X, 12 cores and 24 threads, for the brokers and the clients both.

Every run passed every check, with 0 publish errors.

10,000 queues at 20,000 msg/s:

| | run 1 | run 2 | run 3 |
|---|---|---|---|
| declares | 5.6 s: 1,792 a second | 5.0 s: 1,987 a second | 3.7 s: 2,700 a second |
| consumers attached, at the worker / the coordinator | 310 / 365 ms | 308 / 361 ms | 324 / 379 ms |
| producers attached, at the worker / the coordinator | 229 / 256 ms | 267 / 296 ms | 277 / 304 ms |
| heap per sender link | 10.0 KiB \* | 6.1 KiB \* | 6.8 KiB |
| heap per receiver link | 5.8 KiB \* | 5.0 KiB \* | 5.7 KiB |
| publish / consume rate, msg/s | 20,046 / 20,045 | 20,040 / 20,042 | 19,951 / 19,952 |
| consumed, of sent | 99.993% | 100.014% | 100.006% |
| publish latency, p50 / p99 | 23.6 / 232 ms | 24.2 / 244 ms | 28.1 / 2,055 ms |
| end-to-end latency, p50 / p99 | 24.0 / 200 ms | 24.5 / 214 ms | 28.3 / 2,042 ms |

\* Runs 1 and 2 came before `run.sh` sent its first stop-all, so their growth includes OMB's recorders. Here those are taken out: 94,214 KiB, measured on their own. Without that, their summaries say 19.4 and 15.6 KiB per sender link, and 15.3 and 14.5 KiB per receiver link.

The heap numbers are of two kinds. Run 3's are measured as the committed `run.sh` measures them. Runs 1 and 2 used earlier versions of `run.sh`, and their heap numbers are raw readings minus a baseline constant measured elsewhere, so they are less comparable.

100 queues at 5,000 msg/s:

| | run 1 | run 2 | run 3 |
|---|---|---|---|
| declares | 125 ms: 803 a second | 189 ms: 530 a second | 176 ms: 568 a second |
| consumers attached, at the worker / the coordinator | 29 / 37 ms | 29 / 38 ms | 76 / 85 ms |
| producers attached, at the worker / the coordinator | 22 / 28 ms | 23 / 28 ms | 164 / 170 ms |
| publish / consume rate, msg/s | 5,006 / 5,006 | 5,006 / 5,006 | 5,006 / 5,006 |
| consumed, of sent | 100.000% | 100.003% | 99.997% |
| publish latency, p50 / p99 | 8.6 / 77 ms | 9.1 / 144 ms | 9.0 / 108 ms |
| end-to-end latency, p50 / p99 | 9.7 / 89 ms | 10.2 / 160 ms | 10.1 / 129 ms |

What they say:

- **Declares:** 1,792 to 2,700 a second, at the default `declareConcurrency` of 16. At the slowest of these, 100,000 declares take 56 s, well inside the 300 s OMB allows `/create-topics`. That holds if the rate holds past 10,000 queues, which these runs don't test. The 100-queue runs are too short to give a rate.
- **Attaches:** 10,000 links attach in 0.23–0.32 s at the worker, and 0.26–0.38 s as the coordinator sees it. The producers' times are upper bounds: the consumer worker's second heap reading, a full GC on the same CPUs, starts as they attach.
- **Heap per link:** 6–10 KiB per sender link, and 5–6 KiB per receiver link, at 10,000 links. Run 3, at 100 links, grew by about 8.5 MiB on each worker, 86 KiB per link. So between 100 and 10,000 links each further link took 6.0 KiB as a sender and 4.9 KiB as a receiver, and the driver's fixed cost is about 8 MiB a worker. At 25,000 links a worker, as at 100,000 queues on 8 clients, the links take at most about 250 MiB of the 4 GiB heap, and the producer buffer up to 512 MiB more.
- **Latency:** these runs check the driver; one host's brokers aren't the POC's performance. At 10,000 queues, each run's p99 rose to about 1 s or more in the 10th and 11th of its 12 periods, 150–170 s after the load started, and fell back after. Run 3's reached 3.1 s, and stayed above 1 s through period 12. The host topic `queues` has a `segment.ms` of 30 s and a `retention.ms` of 120 s, so its first segments come up for deletion about then. That is a guess, not checked.
- **At each run's end,** the producer worker logged `Write error on message` for each send still in flight, as described under Settings: 754, 861 and 2,661 times in the 10,000-queue runs, and not at all in the 100-queue runs.
