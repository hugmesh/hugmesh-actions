package net.hugmesh.actions.sync;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.reactive.function.client.WebClient;
import net.hugmesh.actions.kube.FakeKubeApi;
import net.hugmesh.actions.kube.KubernetesBatchClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Contract for {@link TubeDownloadDispatchAction}: off means no Kubernetes call; no
 * template means tube is not installed; one batch at a time; and a dispatched Job is the
 * template's job spec, owned by the CronJob, labelled, with a TTL.
 */
class TubeDownloadDispatchActionTest {

    static final String CRONJOB = """
        {"apiVersion":"batch/v1","kind":"CronJob",
         "metadata":{"name":"tube-downloader","namespace":"hugmesh-tube","uid":"0c1d-uid"},
         "spec":{"suspend":true,"schedule":"*/10 * * * *",
           "jobTemplate":{"metadata":{"labels":{"app":"tube-downloader"}},
             "spec":{"backoffLimit":0,"activeDeadlineSeconds":3000,
               "template":{"metadata":{"labels":{"app":"tube-downloader"}},
                 "spec":{"serviceAccountName":"tube-downloader","restartPolicy":"Never",
                   "containers":[{"name":"downloader","image":"hugmesh/tube-downloader"}]}}}}}}
        """;

    @TempDir Path dir;
    private FakeKubeApi api;
    private SimpleMeterRegistry registry;
    private KubernetesBatchClient client;

    @BeforeEach
    void setUp() throws Exception {
        api = new FakeKubeApi();
        Path token = dir.resolve("token");
        Files.writeString(token, "actions-sa-token\n");
        client = new KubernetesBatchClient(WebClient.create(api.baseUrl()), token, Duration.ofSeconds(5));
        registry = new SimpleMeterRegistry();
    }

    @AfterEach
    void tearDown() {
        api.close();
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<KubernetesBatchClient> provider(KubernetesBatchClient c) {
        ObjectProvider<KubernetesBatchClient> p = Mockito.mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(c);
        return p;
    }

    private TubeDownloadDispatchAction action(boolean enabled) {
        return new TubeDownloadDispatchAction(provider(client), enabled, "hugmesh-tube", "tube-downloader", registry);
    }

    private double count(String name) {
        return registry.get(name).counter().count();
    }

    @Test
    @SuppressWarnings("unchecked")
    void disabled_makesNoKubernetesCall() {
        ObjectProvider<KubernetesBatchClient> p = Mockito.mock(ObjectProvider.class);
        new TubeDownloadDispatchAction(p, false, "hugmesh-tube", "tube-downloader", registry).runTick();
        verifyNoInteractions(p);
        assertThat(api.seen()).isEmpty();
    }

    @Test
    void noTemplate_meansTubeNotInstalled_andNothingIsCreated() {
        assertThat(action(true).runOnce(client).block()).isEqualTo("not_installed");
        assertThat(api.seen()).extracting(FakeKubeApi.Seen::method).containsExactly("GET");
        assertThat(count("actions.tube_downloads.not_installed")).isEqualTo(1.0);
    }

    @Test
    void aRunningDispatchedJob_skipsTheTick() {
        api.cronJob(CRONJOB);
        api.jobList("{\"items\":[{\"metadata\":{\"name\":\"tube-downloader-a\"},\"status\":{\"active\":1}}]}");
        assertThat(action(true).runOnce(client).block()).isEqualTo("still_running");
        assertThat(api.seen()).noneMatch(s -> s.method().equals("POST"));
        assertThat(count("actions.tube_downloads.still_running")).isEqualTo(1.0);
    }

    @Test
    void finishedJobsOnly_dispatchesOneFromTheTemplate() {
        api.cronJob(CRONJOB);
        api.jobList("{\"items\":[{\"status\":{\"conditions\":[{\"type\":\"Complete\",\"status\":\"True\"}]}},"
                + "{\"status\":{\"conditions\":[{\"type\":\"Failed\",\"status\":\"True\"}]}}]}");
        assertThat(action(true).runOnce(client).block()).isEqualTo("dispatched");

        List<FakeKubeApi.Seen> posts = api.seen().stream().filter(s -> s.method().equals("POST")).toList();
        assertThat(posts).hasSize(1);
        String body = posts.get(0).body();
        assertThat(posts.get(0).uri()).isEqualTo("/apis/batch/v1/namespaces/hugmesh-tube/jobs");
        assertThat(body).contains("\"generateName\":\"tube-downloader-\"")
                .contains("\"hugmesh.net/dispatched-by\":\"hugmesh-actions\"")
                .contains("\"uid\":\"0c1d-uid\"")
                .contains("\"kind\":\"CronJob\"")
                .contains("\"ttlSecondsAfterFinished\":3600")
                .contains("\"serviceAccountName\":\"tube-downloader\"")
                .contains("\"image\":\"hugmesh/tube-downloader\"")
                .doesNotContain("\"schedule\"")
                .doesNotContain("\"suspend\"");
        assertThat(count("actions.tube_downloads.dispatched")).isEqualTo(1.0);
    }

    @Test
    void everyCall_carriesThePodsOwnToken_andTheListIsScopedToDispatchedJobs() {
        api.cronJob(CRONJOB);
        action(true).runOnce(client).block();
        assertThat(api.seen()).allMatch(s -> "Bearer actions-sa-token".equals(s.authorization()));
        assertThat(java.net.URLDecoder.decode(api.seen().get(1).uri(), java.nio.charset.StandardCharsets.UTF_8))
                .endsWith("?labelSelector=hugmesh.net/dispatched-by=hugmesh-actions,"
                        + "hugmesh.net/job-template=tube-downloader");
    }

    @Test
    void aJustCreatedJobWithNoStatus_countsAsRunning() {
        assertThat(TubeDownloadDispatchAction.isRunning(Map.of())).isTrue();
        assertThat(TubeDownloadDispatchAction.isRunning(Map.of("status", Map.of("active", 0)))).isTrue();
        assertThat(TubeDownloadDispatchAction.isRunning(Map.of("status", Map.of("conditions",
                List.of(Map.of("type", "Complete", "status", "False")))))).isTrue();
        assertThat(TubeDownloadDispatchAction.isRunning(Map.of("status", Map.of("conditions",
                List.of(Map.of("type", "Complete", "status", "True")))))).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void jobFrom_keepsTheTemplatesOwnTtl_andRefusesABrokenTemplate() {
        Map<String, Object> withTtl = Map.of(
                "metadata", Map.of("name", "tube-downloader", "uid", "u"),
                "spec", Map.of("jobTemplate", Map.of("spec", Map.of("ttlSecondsAfterFinished", 60))));
        Map<String, Object> spec = (Map<String, Object>) TubeDownloadDispatchAction
                .jobFrom(withTtl, "tube-downloader").get("spec");
        assertThat(spec.get("ttlSecondsAfterFinished")).isEqualTo(60);

        assertThatThrownBy(() -> TubeDownloadDispatchAction.jobFrom(
                Map.of("metadata", Map.of("uid", "u"), "spec", Map.of()), "tube-downloader"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TubeDownloadDispatchAction.jobFrom(
                Map.of("metadata", Map.of(), "spec", Map.of("jobTemplate", Map.of("spec", Map.of()))),
                "tube-downloader"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aRefusedCreate_isAnError_notADispatch() {
        api.cronJob(CRONJOB);
        api.createStatus(403);
        assertThatThrownBy(() -> action(true).runOnce(client).block()).isInstanceOf(RuntimeException.class);
        assertThat(count("actions.tube_downloads.dispatched")).isEqualTo(0.0);
    }
}
