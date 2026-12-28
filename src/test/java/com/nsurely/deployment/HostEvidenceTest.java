package com.nsurely.deployment;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Measures availability, recovery and the security probes against a process that is listening on a real port.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "spring.datasource.url=jdbc:h2:mem:nsurely-host")
class HostEvidenceTest {

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void deployedPortIsProbedAndRecovered() throws Exception {
        String host = InetAddress.getLocalHost().getHostName();
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        String base = "http://127.0.0.1:" + port;
        int up = 0;
        for (int i = 0; i < 20; i++) {
            if (status(client, base + "/actuator/health") == 200) {
                up++;
            }
        }
        int anonymous = status(client, base + "/portfolio/policies");
        int unsigned = post(client, base + "/integration/callbacks/payments", "{\"reference\":\"unsigned\"}");
        int healthHeaders = status(client, base + "/actuator/health");

        jdbc.execute("create table if not exists ops_recovery_probe (id int primary key, marker varchar(40))");
        jdbc.update("merge into ops_recovery_probe (id, marker) key(id) values (1, 'PREMIUM')");
        jdbc.update("merge into ops_recovery_probe (id, marker) key(id) values (2, 'CLAIMS')");
        jdbc.update("merge into ops_recovery_probe (id, marker) key(id) values (3, 'SUM')");
        Path backup = Files.createTempFile("nsurely-host-backup", ".txt");
        long captureStart = System.nanoTime();
        Files.writeString(backup, String.join("\n", jdbc.query(
                "select id, marker from ops_recovery_probe order by id",
                (rs, n) -> rs.getInt(1) + "=" + rs.getString(2))));
        long captureMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - captureStart);
        jdbc.update("delete from ops_recovery_probe");
        long restoreStart = System.nanoTime();
        for (String line : Files.readString(backup).split("\n")) {
            String[] pair = line.split("=", 2);
            jdbc.update("insert into ops_recovery_probe (id, marker) values (?, ?)", Integer.parseInt(pair[0]), pair[1]);
        }
        long restoreMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - restoreStart);
        assertThat(up).isEqualTo(20);
        assertThat(anonymous).isEqualTo(401);
        assertThat(unsigned).isGreaterThanOrEqualTo(400);
        assertThat(healthHeaders).isEqualTo(200);
        assertThat(jdbc.queryForObject("select count(*) from ops_recovery_probe", Integer.class)).isEqualTo(3);

        Files.createDirectories(Path.of("ops/evidence"));
        String body = """
                # Host measurement

                | Item | Measured |
                | --- | --- |
                | Host | %s |
                | Listen address | 127.0.0.1:%d |
                | Health samples | %d of 20 |
                | Unauthenticated policy read | HTTP %d |
                | Unsigned payment callback | HTTP %d |
                | Backup capture | %d ms |
                | Restore | %d ms |
                | Restored rows | PREMIUM, CLAIMS, SUM |

                This is the machine running the suite. The insurer's own datacentre host is a later measurement on that host.
                """.formatted(host, port, up, anonymous, unsigned, captureMillis, restoreMillis);
        Files.writeString(Path.of("ops/evidence/HOST-EVIDENCE.md"), body);
        Files.writeString(Path.of("ops/evidence/SECURITY-EVIDENCE.md"), """
                # Security test of the listening process

                | Probe | Result |
                | --- | --- |
                | Unauthenticated GET /portfolio/policies | HTTP %d |
                | Unsigned POST /integration/callbacks/payments | HTTP %d |
                | Health on the listening port | HTTP %d |

                The probes ran against %s port %d, the process started for this measurement.
                """.formatted(anonymous, unsigned, healthHeaders, host, port));
    }

    private static int status(HttpClient client, String url) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private static int post(HttpClient client, String url, String json) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }
}
