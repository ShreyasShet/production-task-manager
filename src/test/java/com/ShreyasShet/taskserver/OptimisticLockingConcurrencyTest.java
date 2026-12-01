package com.ShreyasShet.taskserver;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OptimisticLockingConcurrencyTest {

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> send(String method, String path, String json) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(json))
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    @RepeatedTest(20)
    void concurrentUpdatesWithSameVersion_oneWins_oneGets409() throws Exception {
        // 1. Create a task and read its version
        var created = send("POST", "/tasks", """
            {"title":"lock-test","description":"initial"}""");
        assertThat(created.statusCode()).isIn(200, 201);

        Number id = JsonPath.read(created.body(), "$.id");
        Number version = JsonPath.read(created.body(), "$.version");

        long historyBefore = jdbc.queryForObject(
                "SELECT COUNT(*) FROM task_status_history WHERE task_id = ?", Long.class, id.longValue());

        // 2. Fire two PUTs at the same time, both carrying the same version
        int threads = 2;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);

        List<Future<Integer>> results = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final int n = i;
            results.add(pool.submit(() -> {
                ready.countDown();
                go.await();                       // all threads released together
                String body = """
                    {"title":"updated-by-%d","description":"x","status":"in-progress","version":%d}"""
                        .formatted(n, version.longValue());
                var resp = send("PUT", "/tasks/" + id, body);
                System.out.println("PUT " + n + " -> " + resp.statusCode() + " " + resp.body());
                return resp.statusCode();
            }));
        }
        ready.await();
        go.countDown();

        List<Integer> statuses = new ArrayList<>();
        for (var f : results) statuses.add(f.get(10, TimeUnit.SECONDS));
        pool.shutdown();

        // 3. Exactly one 200 and one 409
        assertThat(statuses).containsExactlyInAnyOrder(200, 409);

        // 4. Exactly one new history row
        long historyAfter = jdbc.queryForObject(
                "SELECT COUNT(*) FROM task_status_history WHERE task_id = ?", Long.class, id.longValue());
        assertThat(historyAfter - historyBefore).isEqualTo(1);
    }
}