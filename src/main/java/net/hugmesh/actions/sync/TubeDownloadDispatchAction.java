package net.hugmesh.actions.sync;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import net.hugmesh.actions.kube.KubernetesBatchClient;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Starts the LocalTube download worker (hugmesh-tube-bff-api#7) — a DEFAULT-OFF scheduled
 * dispatcher that runs one yt-dlp download batch at a time as a Kubernetes Job.
 *
 * <p>The worker itself (tube-bff-api's {@code downloader/tube_worker.py}) claims queued jobs
 * from tube-bff-api, downloads them onto the shared tube-content volume on the GPU node,
 * reports each result and exits. What it runs as, where it runs and what it mounts is NOT
 * decided here: the hugmesh-generator ships it as the job template of a SUSPENDED CronJob
 * ({@code tube-downloader} in {@code hugmesh-tube}), which never fires on its own. This
 * action is what starts it: each tick it copies that CronJob's job template into a new Job,
 * the way {@code kubectl create job --from=cronjob/tube-downloader} does.
 *
 * <p><b>Inert by default, twice over:</b>
 * <ol>
 *   <li>{@code app.actions.tube-downloads.enabled=false} (default) → {@link #runTick()}
 *       returns before any call.</li>
 *   <li>{@link KubernetesBatchClient}'s config is {@code @ConditionalOnProperty(enabled=true)},
 *       so the client bean does not exist when off; this action short-circuits if it is
 *       absent.</li>
 * </ol>
 *
 * <p>Tick (every {@code app.actions.tube-downloads.interval-ms}, default 10 min):
 * <ol>
 *   <li>Read the template CronJob. Not there (404) → tube is not installed on this mesh;
 *       skip quietly ({@code not_installed}).</li>
 *   <li>List the Jobs this action started (label {@value #DISPATCH_LABEL}). One still
 *       running → skip ({@code still_running}): one batch at a time, so two workers never
 *       race for the same GPU and disk.</li>
 *   <li>Otherwise create one Job from the template ({@code dispatched}).</li>
 * </ol>
 *
 * <p>The Job is owned by the CronJob (an ownerReference), so deselecting tube, which prunes
 * the CronJob, garbage-collects every dispatched Job and its pod. A finished Job is removed
 * after {@code ttlSecondsAfterFinished} (the template's, or {@value #DEFAULT_TTL_SECONDS} s).
 *
 * <p>Metrics: {@code actions.tube_downloads.{dispatched,still_running,not_installed,errors}}.
 */
@Service
public class TubeDownloadDispatchAction {

    private static final Logger log = LoggerFactory.getLogger(TubeDownloadDispatchAction.class);

    /** Label on every Job this action creates; also its list selector. */
    static final String DISPATCH_LABEL = "hugmesh.net/dispatched-by";
    static final String DISPATCH_VALUE = "hugmesh-actions";
    /** Label naming the template the Job was made from. */
    static final String TEMPLATE_LABEL = "hugmesh.net/job-template";
    static final int DEFAULT_TTL_SECONDS = 3600;

    private final ObjectProvider<KubernetesBatchClient> clientProvider;
    private final boolean enabled;
    private final String namespace;
    private final String templateName;

    private final Counter dispatched;
    private final Counter stillRunning;
    private final Counter notInstalled;
    private final Counter errors;

    public TubeDownloadDispatchAction(
            ObjectProvider<KubernetesBatchClient> clientProvider,
            @Value("${app.actions.tube-downloads.enabled:false}") boolean enabled,
            @Value("${app.actions.tube-downloads.namespace:hugmesh-tube}") String namespace,
            @Value("${app.actions.tube-downloads.template-cronjob:tube-downloader}") String templateName,
            MeterRegistry registry) {
        this.clientProvider = clientProvider;
        this.enabled = enabled;
        this.namespace = namespace;
        this.templateName = templateName;
        this.dispatched = Counter.builder("actions.tube_downloads.dispatched")
                .description("Download worker Jobs started from the tube-downloader template")
                .register(registry);
        this.stillRunning = Counter.builder("actions.tube_downloads.still_running")
                .description("Ticks skipped because a dispatched download Job is still running")
                .register(registry);
        this.notInstalled = Counter.builder("actions.tube_downloads.not_installed")
                .description("Ticks skipped because the tube-downloader template is absent (tube not installed)")
                .register(registry);
        this.errors = Counter.builder("actions.tube_downloads.errors")
                .description("Dispatch ticks that failed to read the template, list Jobs or create one")
                .register(registry);
    }

    /** Whether the dispatcher is enabled on this instance. */
    public boolean isEnabled() { return enabled; }

    @PostConstruct
    void start() {
        if (enabled) {
            log.info("[tube-downloads] configured: namespace={} template=cronjob/{}", namespace, templateName);
        } else {
            log.info("[tube-downloads] DISABLED (app.actions.tube-downloads.enabled=false) — no Kubernetes call");
        }
    }

    @Scheduled(
        fixedDelayString = "${app.actions.tube-downloads.interval-ms:600000}",
        initialDelayString = "${app.actions.tube-downloads.initial-delay-ms:60000}")
    public void runTick() {
        if (!enabled) {
            return; // INERT — feature off.
        }
        KubernetesBatchClient client = clientProvider.getIfAvailable();
        if (client == null) {
            log.debug("[tube-downloads] enabled but the Kubernetes client bean is absent — skipping tick");
            return;
        }
        runOnce(client)
            .doOnError(e -> {
                errors.increment();
                log.warn("[tube-downloads] tick failed: {}", e.getMessage());
            })
            .onErrorResume(e -> Mono.empty())
            .subscribe();
    }

    /** One tick. Emits what it did: {@code dispatched}, {@code still_running} or
     *  {@code not_installed}. */
    Mono<String> runOnce(KubernetesBatchClient client) {
        return client.getCronJob(namespace, templateName).flatMap(maybe -> {
            if (maybe.isEmpty()) {
                notInstalled.increment();
                log.debug("[tube-downloads] cronjob/{} not found in {} — tube not installed", templateName, namespace);
                return Mono.just("not_installed");
            }
            Map<String, Object> cronJob = maybe.get();
            return client.listJobs(namespace, DISPATCH_LABEL + "=" + DISPATCH_VALUE + ","
                            + TEMPLATE_LABEL + "=" + templateName)
                    .flatMap(jobs -> {
                        if (jobs.stream().anyMatch(TubeDownloadDispatchAction::isRunning)) {
                            stillRunning.increment();
                            return Mono.just("still_running");
                        }
                        return client.createJob(namespace, jobFrom(cronJob, templateName))
                                .doOnNext(name -> {
                                    dispatched.increment();
                                    log.info("[tube-downloads] started job/{}", name);
                                })
                                .thenReturn("dispatched");
                    });
        });
    }

    /**
     * Whether a Job is still going: it has active pods, or it has neither finished nor
     * failed yet (just created, pods not scheduled). A Job with a Complete or Failed
     * condition is done.
     */
    @SuppressWarnings("unchecked")
    static boolean isRunning(Map<String, Object> job) {
        Map<String, Object> status = job.get("status") instanceof Map<?, ?> s
                ? (Map<String, Object>) s : Map.of();
        if (status.get("active") instanceof Number n && n.intValue() > 0) {
            return true;
        }
        if (status.get("conditions") instanceof List<?> conditions) {
            for (Object c : conditions) {
                if (c instanceof Map<?, ?> cond
                        && ("Complete".equals(cond.get("type")) || "Failed".equals(cond.get("type")))
                        && "True".equals(cond.get("status"))) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * The Job to create from a CronJob: its {@code spec.jobTemplate} copied as it stands,
     * named {@code <template>-<random>}, labelled as dispatched by this action, owned by the
     * CronJob, and with a finished-Job TTL when the template sets none.
     *
     * @throws IllegalArgumentException when the CronJob has no job template or no uid
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> jobFrom(Map<String, Object> cronJob, String templateName) {
        Map<String, Object> meta = cronJob.get("metadata") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Map.of();
        Map<String, Object> spec = cronJob.get("spec") instanceof Map<?, ?> s
                ? (Map<String, Object>) s : Map.of();
        if (!(spec.get("jobTemplate") instanceof Map<?, ?> rawTemplate)
                || !(rawTemplate.get("spec") instanceof Map<?, ?> rawJobSpec)) {
            throw new IllegalArgumentException("cronjob/" + templateName + " has no spec.jobTemplate.spec");
        }
        Object uid = meta.get("uid");
        if (!(uid instanceof String u) || u.isBlank()) {
            throw new IllegalArgumentException("cronjob/" + templateName + " has no metadata.uid");
        }
        Map<String, Object> template = (Map<String, Object>) rawTemplate;
        Map<String, Object> templateMeta = template.get("metadata") instanceof Map<?, ?> tm
                ? (Map<String, Object>) tm : Map.of();

        Map<String, Object> labels = new LinkedHashMap<>();
        if (templateMeta.get("labels") instanceof Map<?, ?> l) {
            l.forEach((k, v) -> labels.put(String.valueOf(k), v));
        }
        labels.put(DISPATCH_LABEL, DISPATCH_VALUE);
        labels.put(TEMPLATE_LABEL, templateName);

        Map<String, Object> jobMeta = new LinkedHashMap<>();
        jobMeta.put("generateName", templateName + "-");
        jobMeta.put("labels", labels);
        if (templateMeta.get("annotations") instanceof Map<?, ?> a) {
            jobMeta.put("annotations", a);
        }
        jobMeta.put("ownerReferences", List.of(Map.of(
                "apiVersion", "batch/v1",
                "kind", "CronJob",
                "name", Optional.ofNullable(meta.get("name")).orElse(templateName),
                "uid", u,
                "controller", false,
                "blockOwnerDeletion", false)));

        Map<String, Object> jobSpec = new LinkedHashMap<>((Map<String, Object>) rawJobSpec);
        jobSpec.putIfAbsent("ttlSecondsAfterFinished", DEFAULT_TTL_SECONDS);

        Map<String, Object> job = new LinkedHashMap<>();
        job.put("apiVersion", "batch/v1");
        job.put("kind", "Job");
        job.put("metadata", jobMeta);
        job.put("spec", jobSpec);
        return job;
    }
}
