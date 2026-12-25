#!/usr/bin/env bash
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
# http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#

# The AMQP driver's local check: one OMB workload, run by two workers on this
# host against a local three-node Redpanda queues POC cluster.
#
#   driver-amqp/local-check/run.sh <workload.yaml>
#
# The cluster comes from the queues demo's own script,
# $QUEUES_DEMO/tools/queues-demo/run.sh --cluster-only, which builds the demo
# branch's broker and rpk with bazel. The cluster, the workers and the
# benchmark all run in this one process tree, so they share a network even
# where each command gets a network of its own.
#
# Environment:
#   QUEUES_DEMO  the queues demo worktree; default /mnt/brel/worktrees/queues-demo
#   CLIENT_CPUS  the CPUs for the JVMs, away from the brokers'; default 6-11,18-23
#   JAVA_HOME    a JDK with jcmd; default ~/.local/jdk17
#
# OMB must be built first (mvn clean install -Dlicense.skip=true), and the
# demo's ports and 9095-9098 must be free. The check writes result.json, the
# logs and summary.txt to a new directory under $TMPDIR, and prints its path.
# It exits 0 if the benchmark finished, met every check in summary.txt, and
# left nothing running.

set -Eeuo pipefail
trap 'echo "failed at line $LINENO: $BASH_COMMAND" >&2' ERR

if (($# != 1)); then
  echo "usage: $0 <workload.yaml>" >&2
  exit 2
fi
workload=$(realpath -e -- "$1")
omb=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
QUEUES_DEMO=${QUEUES_DEMO:-/mnt/brel/worktrees/queues-demo}
CLIENT_CPUS=${CLIENT_CPUS:-6-11,18-23}
JAVA_HOME=${JAVA_HOME:-$HOME/.local/jdk17}
java=$JAVA_HOME/bin/java
jcmd=$JAVA_HOME/bin/jcmd
demo=$QUEUES_DEMO/tools/queues-demo/run.sh
driver=driver-amqp/amqp.yaml
# Worker 9095 takes stats port 9097, and 9096 takes 9098: the cluster holds
# 9092-9094 and 8081-8083.
worker_ports=(9095 9096)
# The demo script's ports, as it lists them, then the workers'.
ports=(3000 3001 5672 5673 5674 "${MONITOR_LISTEN:-127.0.0.1:8800}" 8801 8802)
ports[5]=${ports[5]##*:}
for node in 0 1 2; do
  ports+=($((9092 + node)) $((9644 + node)) $((33145 + node)) $((8081 + node)) $((18092 + node)))
done
ports+=(9095 9096 9097 9098)

cd "$omb"
for f in "$java" "$jcmd"; do
  if [[ ! -x $f ]]; then
    echo "$f not found: point JAVA_HOME at a JDK" >&2
    exit 1
  fi
done
if [[ ! -x $demo ]]; then
  echo "$demo not found: point QUEUES_DEMO at the queues demo worktree" >&2
  exit 1
fi
if [[ ! -f benchmark-framework/target/classpath.txt ]]; then
  echo "OMB isn't built: run mvn clean install -Dlicense.skip=true in $omb" >&2
  exit 1
fi
classpath=benchmark-framework/target/classes:$(cat benchmark-framework/target/classpath.txt)
# The demo script checks its own ports before it starts.
for port in 9095 9096 9097 9098; do
  if [[ -n $(ss -Htln "sport = :$port") ]]; then
    echo "port $port is in use; ss -tlnp 'sport = :$port' shows the process" >&2
    exit 1
  fi
done

base=${TMPDIR:-/tmp}/amqp-local-check
mkdir -p "$base"
out=$(mktemp -d "$base/$(basename "$workload" .yaml)-$(date +%Y%m%d-%H%M%S)-XXXX")
# The demo script's WORK_DIR. Every process of the cluster names a file in it.
work=$out/demo-work
mkdir "$work"
# The same as a pattern for pgrep, which takes a regex.
work_re=$(sed 's/[][\\.*^$+?(){}|]/\\&/g' <<<"$work/")

say() { echo "$(date +%T) $*" | tee -a "$out/run.log"; }

# Whether a process is up. A child that has exited but isn't reaped yet isn't.
alive() {
  local state
  state=$(ps -o stat= -p "$1" 2>/dev/null) || return 1
  [[ $state != Z* ]]
}

demo_pid=
cluster_sid=
bench_pid=
worker_pids=()

# stop_jvm <name> <pid>: SIGTERM, then SIGKILL if it's still up after 30 s.
stop_jvm() {
  local name=$1 pid=$2 deadline=$((SECONDS + 30))
  alive "$pid" || return 0
  say "stopping $name (pid $pid)"
  kill -TERM "$pid" 2>/dev/null
  while alive "$pid" && ((SECONDS < deadline)); do
    sleep 0.2
  done
  if alive "$pid"; then
    say "$name is still up after 30 s; killing it"
    kill -KILL "$pid" 2>/dev/null
  fi
  wait "$pid" 2>/dev/null
}

# Stops the demo script as Ctrl-C does, with SIGINT to its process group. Its
# own trap then stops the cluster, and kills it if it takes over 60 s.
stop_demo() {
  local start=$SECONDS rc=0
  if ! alive "$demo_pid"; then
    wait "$demo_pid" 2>/dev/null || rc=$?
    cleanup_notes+=("the demo script had exited on its own ($rc)")
    return 0
  fi
  say "stopping the demo script (pid $demo_pid) with SIGINT; its trap stops the cluster"
  kill -INT -- "-$demo_pid" 2>/dev/null
  while alive "$demo_pid" && ((SECONDS < start + 120)); do
    sleep 0.5
  done
  if alive "$demo_pid"; then
    say "the demo script is still up after 120 s; killing its process group"
    kill -KILL -- "-$demo_pid" 2>/dev/null
  fi
  wait "$demo_pid" 2>/dev/null || rc=$?
  cleanup_notes+=("the demo script exited ($rc), $((SECONDS - start)) s after its SIGINT")
}

# Checks that nothing of this run is left: no process in the cluster's session
# or whose command line names a file in $work, and none of the ports
# listening. A process the run recorded at "cluster ready" that is still up in
# that session gets SIGKILL; anything else is only reported, since this run
# may not own it.
check_leftovers() {
  local pid sid left=() killed=() busy=()
  if [[ -f $out/cluster.pids ]]; then
    while read -r pid; do
      # Only if it's still in the cluster's session: a pid can be reused.
      sid=$(ps -o sid= -p "$pid" 2>/dev/null | tr -d ' ')
      if [[ $sid == "$cluster_sid" ]] && alive "$pid"; then
        kill -KILL "$pid" 2>/dev/null && killed+=("$pid")
      fi
    done <"$out/cluster.pids"
    if ((${#killed[@]})); then
      say "killed processes of this run's cluster that were left: ${killed[*]}"
      cleanup_notes+=("killed processes of this run's cluster that were left: ${killed[*]}")
      sleep 1
    fi
  fi
  mapfile -t left < <({
    pgrep -af -- "$work_re"
    if [[ -n $cluster_sid ]]; then
      ps -o pid=,args= --sid "$cluster_sid"
    fi
  } 2>/dev/null | sed 's/^ *//' | sort -u)
  if ((${#left[@]})); then
    cleanup_notes+=("processes left from the cluster or WORK_DIR:" "${left[@]/#/    }")
    leftovers=true
  else
    cleanup_notes+=("processes left from the cluster or WORK_DIR: none")
  fi
  for port in "${ports[@]}"; do
    if [[ -n $(ss -Htln "sport = :$port") ]]; then
      busy+=("$port")
    fi
  done
  if ((${#busy[@]})); then
    cleanup_notes+=("listening on the demo's ports or 9095-9098: ${busy[*]} (ss -tlnp shows who)")
    leftovers=true
  else
    cleanup_notes+=("listening on the demo's ports or 9095-9098: none")
  fi
}

cleanup_notes=()
leftovers=false
cleanup() {
  local rc=$? i note
  trap '' INT TERM HUP
  trap - ERR
  set +eu
  if [[ -n $bench_pid ]]; then
    stop_jvm "the benchmark" "$bench_pid"
  fi
  for i in "${!worker_pids[@]}"; do
    stop_jvm "worker ${worker_ports[i]}" "${worker_pids[i]}"
  done
  if [[ -n $demo_pid ]]; then
    stop_demo
  fi
  check_leftovers
  if [[ -f $out/summary.txt ]]; then
    {
      echo
      echo "cleanup:"
      for note in "${cleanup_notes[@]}"; do
        echo "  $note"
      done
    } >>"$out/summary.txt"
    cat "$out/summary.txt"
  else
    printf '%s\n' "${cleanup_notes[@]}"
  fi
  if $leftovers && ((rc == 0)); then
    rc=1
  fi
  say "logs and results: $out"
  exit "$rc"
}
trap cleanup EXIT
trap 'exit 130' INT TERM HUP

# await_line <file> <ERE> <seconds> <pid> <name>: waits until the file has a
# line that matches, for as long as the process is up.
await_line() {
  local file=$1 pattern=$2 deadline=$((SECONDS + $3)) pid=$4 name=$5
  until grep -Eq -- "$pattern" "$file"; do
    if ! alive "$pid"; then
      tail -n 20 "$file" >&2
      say "$name exited before it logged '$pattern'; its log is $file"
      exit 1
    fi
    if ((SECONDS >= deadline)); then
      say "$name didn't log '$pattern' within $3 s; its log is $file"
      exit 1
    fi
    sleep 0.5
  done
}

# heap_kib <pid> <file>: runs a full GC, then prints the used heap in KiB from
# GC.heap_info. Keeps jcmd's output in the file.
heap_kib() {
  "$jcmd" "$1" GC.run >"$2" 2>&1 &&
    "$jcmd" "$1" GC.heap_info >>"$2" 2>&1 &&
    awk '/heap/ && /total/ {
           for (i = 1; i < NF; i++) if ($i == "used") { v = $(i + 1); sub(/K.*/, "", v); print v; found = 1 }
         }
         END { exit !found }' "$2"
}

say "out: $out"
say "starting the cluster: WORK_DIR=$work $demo --cluster-only"
# Job control gives the demo script a process group of its own, and leaves its
# SIGINT as it is: a background job of a script without it ignores SIGINT,
# and a signal ignored at the start can't be trapped.
set -m
WORK_DIR=$work CLIENT_CPUS=$CLIENT_CPUS "$demo" --cluster-only </dev/null >"$out/demo.log" 2>&1 &
demo_pid=$!
set +m
until grep -q '^cluster ready' "$out/demo.log"; do
  if ! alive "$demo_pid"; then
    rc=0
    wait "$demo_pid" || rc=$?
    demo_pid=
    tail -n 20 "$out/demo.log" >&2
    say "the demo script exited ($rc) before the cluster was ready; its log is $out/demo.log"
    exit 1
  fi
  sleep 2
done
# The demo script starts the cluster in a session of its own: these are its
# processes. Not all of them name $work: grafana's command line doesn't.
if ! node0=$(pgrep -f -- "${work_re}cluster/node0/"); then
  say "found no process of the cluster's node 0"
  exit 1
fi
cluster_sid=$(ps -o sid= -p "${node0%%$'\n'*}" | tr -d ' ')
ps -o pid= --sid "$cluster_sid" | tr -d ' ' >"$out/cluster.pids"
say "cluster ready: session $cluster_sid, $(ps -o comm= --sid "$cluster_sid" | sort | uniq -c | xargs)"

# Queues come only from declares, as on the cloud.
rpk=(bash "$work/rpk.sh"
  -X brokers=127.0.0.1:9092,127.0.0.1:9093,127.0.0.1:9094
  -X admin.hosts=127.0.0.1:9644,127.0.0.1:9645,127.0.0.1:9646)
"${rpk[@]}" topic alter-config queues --set redpanda.queue.create.on.attach=false >>"$out/run.log" 2>&1
config=$("${rpk[@]}" topic describe queues -c)
echo "$config" >>"$out/run.log"
if ! grep -Eq '^redpanda\.queue\.create\.on\.attach[[:space:]]+false' <<<"$config"; then
  say "redpanda.queue.create.on.attach isn't false on queues; see $out/run.log"
  exit 1
fi
say "set redpanda.queue.create.on.attach=false on queues"

if ! reachable=$(taskset -c "$CLIENT_CPUS" "$java" -cp "$classpath" \
  io.openmessaging.benchmark.driver.amqp.ConnectCheck "$driver" 2>&1); then
  say "ConnectCheck failed: $reachable"
  exit 1
fi
say "$reachable"

for port in "${worker_ports[@]}"; do
  set -m
  taskset -c "$CLIENT_CPUS" "$java" -Xms4g -Xmx4g -cp "$classpath" \
    io.openmessaging.benchmark.worker.BenchmarkWorker --port "$port" --stats-port $((port + 2)) \
    </dev/null >"$out/worker-$port.log" 2>&1 &
  worker_pids+=($!)
  set +m
done
for i in "${!worker_ports[@]}"; do
  await_line "$out/worker-${worker_ports[i]}.log" 'Javalin has started' 60 \
    "${worker_pids[i]}" "worker ${worker_ports[i]}"
done
say "workers up: ${worker_ports[*]} (pids ${worker_pids[*]})"

# OMB's 8 latency recorders each allocate a second histogram at their first
# reset, 92 MiB in all, and the benchmark resets them with a stop-all before it
# starts. A stop-all now keeps them out of the heap growth.
for port in "${worker_ports[@]}"; do
  if ! curl -fsS -X POST "http://127.0.0.1:$port/stop-all" >>"$out/run.log" 2>&1; then
    say "worker $port: POST /stop-all failed; see $out/run.log"
    exit 1
  fi
done
declare -A heap_before heap_after
for i in "${!worker_ports[@]}"; do
  port=${worker_ports[i]}
  if kib=$(heap_kib "${worker_pids[i]}" "$out/heap-$port-before.txt"); then
    heap_before[$port]=$kib
    say "worker $port: $kib KiB of heap in use before the benchmark"
  else
    say "worker $port: no heap reading; jcmd failed, see $out/heap-$port-before.txt"
  fi
done

say "running the benchmark: $(basename "$workload")"
set -m
taskset -c "$CLIENT_CPUS" "$java" -cp "$classpath" io.openmessaging.benchmark.Benchmark \
  --drivers "$driver" --workers http://127.0.0.1:9095,http://127.0.0.1:9096 \
  --output "$out/result.json" "$workload" </dev/null >"$out/benchmark.log" 2>&1 &
bench_pid=$!
set +m

# A worker holds all its links once it logs them: OMB creates consumers, then
# producers, and with two workers each worker gets one kind.
pending=("${!worker_ports[@]}")
while ((${#pending[@]})) && alive "$bench_pid"; do
  waiting=()
  for i in "${pending[@]}"; do
    port=${worker_ports[i]}
    if grep -Eq 'Created [0-9]+ (producers|consumers) in' "$out/worker-$port.log"; then
      if kib=$(heap_kib "${worker_pids[i]}" "$out/heap-$port-after.txt"); then
        heap_after[$port]=$kib
        say "worker $port: $kib KiB of heap in use with its links attached"
      else
        say "worker $port: no heap reading; jcmd failed, see $out/heap-$port-after.txt"
      fi
    else
      waiting+=("$i")
    fi
  done
  pending=("${waiting[@]}")
  sleep 0.5
done
bench_rc=0
wait "$bench_pid" || bench_rc=$?
bench_pid=
say "the benchmark exited ($bench_rc)"

heaps=()
for port in "${worker_ports[@]}"; do
  heaps+=("$port=${heap_before[$port]:-}:${heap_after[$port]:-}")
done
dirty() { [[ -n $(git -C "$1" status --porcelain --untracked-files=no) ]] && echo yes || echo no; }
checks_rc=0
python3 - "$out" "$workload" "$QUEUES_DEMO" \
  "$(git -C "$QUEUES_DEMO" rev-parse --abbrev-ref HEAD)" "$(git -C "$QUEUES_DEMO" rev-parse HEAD)" \
  "$(dirty "$QUEUES_DEMO")" "$(git rev-parse --abbrev-ref HEAD)" "$(git rev-parse HEAD)" "$(dirty .)" \
  "$bench_rc" "${heaps[@]}" <<'EOF' || checks_rc=$?
import json
import re
import sys
from pathlib import Path

(out, workload, demo_dir, demo_branch, demo_commit, demo_dirty, omb_branch, omb_commit,
 omb_dirty, bench_rc, *heap_args) = sys.argv[1:]
out = Path(out)
heaps = {}
for arg in heap_args:
    port, readings = arg.split("=")
    before, after = readings.split(":")
    heaps[port] = (int(before) if before else None, int(after) if after else None)
ports = list(heaps)


def text(name):
    path = out / name
    return path.read_text(errors="replace") if path.exists() else ""


bench = text("benchmark.log")
workers = {port: text(f"worker-{port}.log") for port in ports}


def created(log, what):
    """The first "Created N <what> in X ms" line, as (N, X)."""
    m = re.search(rf"Created (\d+) {what} in ([0-9.]+(?:E-?[0-9]+)?) ms", log)
    return (int(m[1]), float(m[2])) if m else None


def delivery_checks(log):
    """Each "AMQP delivery check: {...}" line the driver logged as it closed, parsed."""
    return [json.loads(m[1]) for m in re.finditer(r"AMQP delivery check: (\{.*\})", log)]


def problems(log):
    """WARN and ERROR lines, up to the Stop All that ends the run."""
    lines = log.splitlines()
    end = len(lines)
    made = next((i for i, l in enumerate(lines) if re.search(r"Created \d+ (producers|consumers) in", l)), None)
    if made is not None:
        end = next((i for i in range(made, len(lines)) if "Stop All" in lines[i]), end)
    found = [l for l in lines[:end] if re.search(r"\] (WARN|ERROR) +- ", l)]
    after = [l for l in lines[end:] if re.search(r"\] (WARN|ERROR) +- ", l)]
    return found, after


lines = []
say = lines.append
say(f"AMQP driver local check: {Path(workload).name}")
say(f"out: {out}")
say(f"broker build: {demo_branch} {demo_commit} ({demo_dir})"
    + (", with uncommitted changes" if demo_dirty == "yes" else ""))
say(f"OMB: {omb_branch} {omb_commit}" + (", with uncommitted changes" if omb_dirty == "yes" else "")
    + "; driver config driver-amqp/amqp.yaml")
say(f"benchmark: exited {bench_rc}")
roles = re.findall(r"Workers list - (producers|consumers): \[([^\]]*)\]", bench)
if roles:
    say("workers: " + "; ".join(f"{kind} {who}" for kind, who in roles))
say("")

topics = created(bench, "topics")
if topics:
    n, ms = topics
    rate = n / (ms / 1000) if ms > 0 else float("inf")
    say(f"declares: {n} queues in {ms:.0f} ms, {rate:.0f} declares/s (the coordinator's \"Created {n} topics\")")
    say(f"  at that rate 100,000 declares take {100000 / rate:.0f} s; OMB allows 300 s")
else:
    say("declares: no \"Created N topics\" line in benchmark.log")
for what in ("consumers", "producers"):
    total = created(bench, what)
    per_worker = [(port, created(log, what)) for port, log in workers.items()]
    per_worker = [(port, c) for port, c in per_worker if c]
    if not total and not per_worker:
        say(f"{what}: no \"Created N {what}\" line")
        continue
    parts = [f"worker {port}: {n} in {ms:.0f} ms" for port, (n, ms) in per_worker]
    if total:
        parts.append(f"coordinator: {total[0]} in {total[1]:.0f} ms")
    say(f"{what} attached: " + "; ".join(parts))
for port, log in workers.items():
    m = re.search(r"sender links per connection: (\d+), receiver links per connection: (\d+)", log)
    if m:
        say(f"links per connection, worker {port}: sender {m[1]}, receiver {m[2]}")
        break
for port, log in workers.items():
    m = re.search(r"sender links: \d+; granted credit .*", log)
    if m:
        say(f"producer credit, worker {port}: {m[0]}")

say("heap per link (used heap after jcmd GC.run: after a stop-all before the benchmark, and once the worker"
    " logged its links):")
for port, log in workers.items():
    links = created(log, "producers") or created(log, "consumers")
    kind = "producers" if created(log, "producers") else "consumers"
    before, after = heaps[port]
    if not links or before is None or after is None:
        say(f"  worker {port}: no reading (links {links}, heap {before} -> {after} KiB)")
        continue
    growth = after - before
    say(f"  worker {port}: {links[0]} {kind}: {before} -> {after} KiB, +{growth} KiB:"
        f" {growth / links[0]:.2f} KiB ({growth * 1024 / links[0]:.0f} bytes) per link")
say("")

checks = []
result = None
try:
    result = json.loads(text("result.json")) if text("result.json") else None
except ValueError as e:
    say(f"result.json doesn't parse: {e}")
if result:
    periods = len(result.get("sent", []))
    sample_s = result.get("sampleRateMillis", 0) / 1000
    sent = sum(result.get("sent", []))
    consumed = sum(result.get("consumed", []))
    failed = result.get("publishFailed", [])
    consume_failed = result.get("consumeFailed", [])
    pub99 = result.get("publishLatency99pct", [])
    e2e99 = result.get("endToEndLatency99pct", [])
    say(f"test phase, from result.json: {periods} periods of {sample_s:g} s")
    share = f"{100 * consumed / sent:.3f}% of sent" if sent else "nothing sent"
    say(f"  sent {sent}, consumed {consumed}: {share}")
    target = re.search(r"^producerRate:\s*(\d+)", Path(workload).read_text(), re.M)
    rates = {k: result.get(k, []) for k in ("publishRate", "consumeRate")}
    say("  mean rates: " + ", ".join(
        f"{k[:-4]} {sum(v) / len(v):.0f} msg/s" for k, v in rates.items() if v)
        + (f" (target {target[1]} msg/s)" if target else ""))
    say(f"  publish errors per period: {failed}")
    say(f"  consume errors per period: {consume_failed}")
    say("  (OMB's period lines here carry no error count: these come from result.json)")
    for name, series in (("publish", pub99), ("end-to-end", e2e99)):
        if series:
            say(f"  {name} latency p99 per period: {len(series)} values, {min(series):.2f} to {max(series):.2f} ms")
        else:
            say(f"  {name} latency p99 per period: none")
    say(f"  aggregated publish latency p50 {result.get('aggregatedPublishLatency50pct', 0):.2f} ms,"
        f" p99 {result.get('aggregatedPublishLatency99pct', 0):.2f} ms;"
        f" end-to-end p50 {result.get('aggregatedEndToEndLatency50pct', 0):.2f} ms,"
        f" p99 {result.get('aggregatedEndToEndLatency99pct', 0):.2f} ms")
    checks.append(("every period reports 0 publish errors", periods > 0 and not any(failed)))
    checks.append(("every period reports 0 consume errors", periods > 0 and not any(consume_failed)))
    checks.append(("publishLatency99pct and endToEndLatency99pct are non-empty", bool(pub99) and bool(e2e99)))
    checks.append(("consumed is within 1% of sent", sent > 0 and abs(consumed - sent) <= sent / 100))
else:
    say("test phase: no result.json")
    checks.append(("result.json written", False))
# Each worker's tallies, added up: counts as they are, hashes modulo 2^64.
reports = {port: delivery_checks(log) for port, log in workers.items()}
counts = dict.fromkeys(("accepted", "refused", "inDoubt", "received", "firstReceived",
                        "uncountedRepeats", "unidentified"), 0)
hashes = dict.fromkeys(("acceptedHash", "inDoubtHash", "receivedHash", "firstReceivedHash"), 0)
for report in (r for rs in reports.values() for r in rs):
    for k in counts:
        counts[k] += report[k]
    for k in hashes:
        hashes[k] = (hashes[k] + int(report[k], 16)) % 2**64
# A broker that marks redeliveries marks each message's first delivery
# first-acquirer: then the first deliveries must match the accepted messages,
# and the repeats, which may come, must each have a delivery-count.
marked = counts["firstReceived"] > 0
got = "firstReceived" if marked else "received"
exactly_once = (counts["accepted"] == counts[got]
                and hashes["acceptedHash"] == hashes[got + "Hash"]
                and counts["unidentified"] == 0)
say("delivery check, every worker's tallies added up:")
say(f"  accepted {counts['accepted']}, received {counts['received']}"
    + (f" ({counts['firstReceived']} first deliveries, {counts['received'] - counts['firstReceived']}"
       f" repeats, {counts['uncountedRepeats']} of them with delivery-count 0)" if marked else "")
    + f"; in doubt {counts['inDoubt']}, refused {counts['refused']}, unidentified {counts['unidentified']}")
say(f"  hashes: accepted {hashes['acceptedHash']:016x},"
    f" {'first deliveries' if marked else 'received'} {hashes[got + 'Hash']:016x}")
for port, rs in reports.items():
    say(f"  worker {port}: " + ("; ".join(
        f"drain {r['drain']}" + (f" after {r['drainMs']} ms" if r["drain"] in ("quiet", "cut-off") else "")
        for r in rs) if rs else "no delivery check line"))
checks.append(("every worker logged one delivery check", all(len(rs) == 1 for rs in reports.values())))
checks.append(("each accepted message's first delivery was received exactly once, and none was in doubt"
               if marked else "each accepted message was received exactly once, and none was in doubt",
               exactly_once and counts["inDoubt"] == 0 and counts["accepted"] > 0))
if marked:
    checks.append(("every repeat had a delivery-count", counts["uncountedRepeats"] == 0))

if "Timed out waiting for consumers to be ready" in bench:
    say("probe: OMB timed out waiting for the consumers to be ready")
elif "All consumers are ready" in bench:
    say("probe: all consumers ready")

say("warnings and errors logged, up to each worker's Stop All:")
for port, log in workers.items():
    found, after = problems(log)
    say(f"  worker {port}: {len(found)}" + (f" (and {len(after)} after its Stop All)" if after else ""))
    for message in sorted({re.sub(r"^.*?\] ", "", l)[:160] for l in found})[:5]:
        say(f"    {message}")
found = [l for l in bench.splitlines() if re.search(r"\] (WARN|ERROR) +- ", l)]
say(f"  coordinator: {len(found)}")
for message in sorted({re.sub(r"^.*?\] ", "", l)[:160] for l in found})[:5]:
    say(f"    {message}")
say("")

checks.insert(0, ("the benchmark exited 0", bench_rc == "0"))
say("checks:")
for name, ok in checks:
    say(f"  {'ok    ' if ok else 'FAILED'} {name}")
(out / "summary.txt").write_text("\n".join(lines) + "\n")
sys.exit(0 if all(ok for _, ok in checks) else 1)
EOF
if ((bench_rc != 0 || checks_rc != 0)); then
  exit 1
fi
