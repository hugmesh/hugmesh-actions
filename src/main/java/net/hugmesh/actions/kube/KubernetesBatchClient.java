package net.hugmesh.actions.kube;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * The few calls this service makes to the Kubernetes API server's {@code batch/v1} group:
 * read one CronJob, list Jobs by label, create a Job. Nothing else.
 *
 * <p>Every call carries this pod's own projected service-account token, read from
 * {@link #tokenFile} on every call because the kubelet rotates it. What the account may do
 * is decided by RBAC in the cluster, not here (the generator grants exactly what
 * {@code TubeDownloadDispatchAction} uses, in the one namespace it uses).
 *
 * <p>JSON is handled as plain maps: the CronJob's job template is copied into the new Job
 * as it stands, so this client never needs to model the pod spec.
 */
public class KubernetesBatchClient {

    private static final ParameterizedTypeReference<Map<String, Object>> JSON =
            new ParameterizedTypeReference<>() { };

    private final WebClient apiServer;
    private final Path tokenFile;
    private final Duration timeout;

    /**
     * @param apiServer a WebClient whose base URL is the API server (TLS trust set up by
     *                  the caller)
     * @param tokenFile this pod's service-account token
     * @param timeout   the upper bound for one call
     */
    public KubernetesBatchClient(WebClient apiServer, Path tokenFile, Duration timeout) {
        this.apiServer = apiServer;
        this.tokenFile = tokenFile;
        this.timeout = timeout;
    }

    /**
     * Read one CronJob.
     *
     * @return the CronJob, or empty when it does not exist (a 404: for an optional
     *         service, "not installed")
     */
    public Mono<Optional<Map<String, Object>>> getCronJob(String namespace, String name) {
        return token().flatMap(t -> apiServer.get()
                        .uri("/apis/batch/v1/namespaces/{ns}/cronjobs/{name}", namespace, name)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(h -> h.setBearerAuth(t))
                        .retrieve()
                        .bodyToMono(JSON)
                        .timeout(timeout))
                .map(Optional::of)
                .onErrorResume(WebClientResponseException.class, e ->
                        e.getStatusCode().value() == HttpStatus.NOT_FOUND.value()
                                ? Mono.just(Optional.empty()) : Mono.error(e));
    }

    /**
     * List the Jobs in {@code namespace} that match {@code labelSelector}.
     *
     * @return the Job objects (the list's {@code items})
     */
    @SuppressWarnings("unchecked")
    public Mono<List<Map<String, Object>>> listJobs(String namespace, String labelSelector) {
        return token().flatMap(t -> apiServer.get()
                        .uri(b -> b.path("/apis/batch/v1/namespaces/{ns}/jobs")
                                .queryParam("labelSelector", "{selector}")
                                .build(namespace, labelSelector))
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(h -> h.setBearerAuth(t))
                        .retrieve()
                        .bodyToMono(JSON)
                        .timeout(timeout))
                .map(list -> list.get("items") instanceof List<?> items
                        ? (List<Map<String, Object>>) items : List.of());
    }

    /**
     * Create a Job.
     *
     * @return the created Job's name (the API server fills it in from {@code generateName})
     */
    @SuppressWarnings("unchecked")
    public Mono<String> createJob(String namespace, Map<String, Object> job) {
        return token().flatMap(t -> apiServer.post()
                        .uri("/apis/batch/v1/namespaces/{ns}/jobs", namespace)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .headers(h -> h.setBearerAuth(t))
                        .bodyValue(job)
                        .retrieve()
                        .bodyToMono(JSON)
                        .timeout(timeout))
                .map(created -> created.get("metadata") instanceof Map<?, ?> m
                        && m.get("name") instanceof String n ? n : "");
    }

    private Mono<String> token() {
        return Mono.fromCallable(() -> {
                    String t = Files.readString(tokenFile, StandardCharsets.UTF_8).strip();
                    if (t.isEmpty()) {
                        throw new IllegalStateException("the service-account token file is empty");
                    }
                    return t;
                })
                .onErrorMap(IOException.class, e ->
                        new IllegalStateException("cannot read the service-account token file"))
                .subscribeOn(Schedulers.boundedElastic());
    }
}
