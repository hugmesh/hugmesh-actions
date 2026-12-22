package net.hugmesh.actions.kube;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

/**
 * A stand-in for the few batch/v1 endpoints {@link KubernetesBatchClient} calls, on a random
 * local port (plain http). The CronJob and the Job list are canned JSON the test sets;
 * every request is recorded.
 */
public final class FakeKubeApi implements AutoCloseable {

    /** One request the server saw. */
    public record Seen(String method, String uri, String authorization, String body) { }

    private final List<Seen> seen = new CopyOnWriteArrayList<>();
    private volatile String cronJob;          // null -> 404
    private volatile String jobList = "{\"kind\":\"JobList\",\"items\":[]}";
    private volatile int createStatus = 201;
    private final DisposableServer server;

    public FakeKubeApi() {
        server = HttpServer.create().host("127.0.0.1").port(0)
                .route(r -> r
                        .get("/apis/batch/v1/namespaces/{ns}/cronjobs/{name}", (req, res) -> {
                            seen.add(new Seen("GET", req.uri(), req.requestHeaders().get("Authorization"), ""));
                            String body = cronJob;
                            if (body == null) {
                                return res.status(404).header("Content-Type", "application/json")
                                        .sendString(Mono.just("{\"kind\":\"Status\",\"code\":404}")).then();
                            }
                            return res.header("Content-Type", "application/json").sendString(Mono.just(body)).then();
                        })
                        .get("/apis/batch/v1/namespaces/{ns}/jobs", (req, res) -> {
                            seen.add(new Seen("GET", req.uri(), req.requestHeaders().get("Authorization"), ""));
                            return res.header("Content-Type", "application/json").sendString(Mono.just(jobList)).then();
                        })
                        .post("/apis/batch/v1/namespaces/{ns}/jobs", (req, res) ->
                                req.receive().aggregate().asString(StandardCharsets.UTF_8).defaultIfEmpty("")
                                        .flatMap(body -> {
                                            seen.add(new Seen("POST", req.uri(),
                                                    req.requestHeaders().get("Authorization"), body));
                                            return res.status(createStatus).header("Content-Type", "application/json")
                                                    .sendString(Mono.just("{\"kind\":\"Job\",\"metadata\":"
                                                            + "{\"name\":\"tube-downloader-x7k2p\"}}")).then();
                                        })))
                .bindNow();
    }

    public void cronJob(String json) { this.cronJob = json; }
    public void jobList(String json) { this.jobList = json; }
    public void createStatus(int status) { this.createStatus = status; }
    public String baseUrl() { return "http://127.0.0.1:" + server.port(); }
    public List<Seen> seen() { return seen; }

    @Override
    public void close() { server.disposeNow(); }
}
