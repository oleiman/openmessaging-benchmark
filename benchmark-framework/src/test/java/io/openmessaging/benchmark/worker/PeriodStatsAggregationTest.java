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
package io.openmessaging.benchmark.worker;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.openmessaging.benchmark.worker.commands.PeriodStats;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;
import org.HdrHistogram.Histogram;
import org.junit.After;
import org.junit.Test;

public class PeriodStatsAggregationTest {

    private final List<HttpServer> workers = new ArrayList<>();

    @After
    public void stopWorkers() {
        workers.forEach(worker -> worker.stop(0));
    }

    /**
     * Tests that, in the DistributedWorkersEnsemble topology, the period stats of a run on several
     * workers are the sum of the workers' period stats, counter by counter.
     */
    @Test
    public void distributedWorkersEnsembleSumsEveryCounter() throws Exception {
        assertSumsEveryCounter(hosts -> new DistributedWorkersEnsemble(hosts, false));
    }

    /**
     * Tests that, in the SwarmWorker topology, the period stats of a run on several workers are the
     * sum of the workers' period stats, counter by counter.
     */
    @Test
    public void swarmWorkerSumsEveryCounter() throws Exception {
        assertSumsEveryCounter(SwarmWorker::new);
    }

    private void assertSumsEveryCounter(Function<List<String>, Worker> topology) throws Exception {
        List<Field> counters = counters();
        assertFalse("PeriodStats has no long counters", counters.isEmpty());

        // A distinct value for each counter on each worker, so that a counter taken from one worker
        // only, or added into another counter, does not come out as the sum.
        PeriodStats first = new PeriodStats();
        PeriodStats second = new PeriodStats();
        for (int i = 0; i < counters.size(); i++) {
            counters.get(i).setLong(first, i + 1);
            counters.get(i).setLong(second, 100L * (i + 1));
        }

        try (Worker worker = topology.apply(Arrays.asList(serve(first), serve(second)))) {
            PeriodStats total = worker.getPeriodStats();
            List<String> notSummed = new ArrayList<>();
            for (int i = 0; i < counters.size(); i++) {
                if (counters.get(i).getLong(total) != 101L * (i + 1)) {
                    notSummed.add(counters.get(i).getName());
                }
            }
            assertEquals("counters not summed across the workers", new ArrayList<String>(), notSummed);
        }
    }

    private static List<Field> counters() {
        List<Field> counters = new ArrayList<>();
        for (Field field : PeriodStats.class.getFields()) {
            if (field.getType() == long.class && !Modifier.isStatic(field.getModifiers())) {
                counters.add(field);
            }
        }
        return counters;
    }

    /**
     * Starts a worker that answers /period-stats with the given stats, encoded as WorkerHandler
     * encodes them, and returns its address.
     */
    private String serve(PeriodStats stats) throws IOException {
        stats.publishLatencyBytes = encode(stats.publishLatency);
        stats.scheduleLatencyBytes = encode(stats.scheduleLatency);
        stats.publishDelayLatencyBytes = encode(stats.publishDelayLatency);
        stats.endToEndLatencyBytes = encode(stats.endToEndLatency);
        byte[] body = new ObjectMapper().writeValueAsBytes(stats);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/period-stats", exchange -> {
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        workers.add(server);
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static byte[] encode(Histogram histogram) {
        return WorkerHandler.toByteArray(WorkerHandler.serializeHistogram(histogram, ByteBuffer.allocate(1024)));
    }
}
