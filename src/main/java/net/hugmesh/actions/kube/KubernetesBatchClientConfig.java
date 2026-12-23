package net.hugmesh.actions.kube;

import java.io.File;
import java.nio.file.Path;
import java.time.Duration;

import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;

/**
 * Wires the {@link KubernetesBatchClient} that {@code TubeDownloadDispatchAction} uses.
 *
 * <p><b>GATED, DEFAULT OFF.</b> The bean exists only when
 * {@code app.actions.tube-downloads.enabled=true} (env {@code TUBE_DOWNLOADS_ENABLED}),
 * the same gating as {@code OidcRoleHookClientConfig}. Off, nothing in this service talks
 * to the Kubernetes API.
 */
@Configuration
@ConditionalOnProperty(prefix = "app.actions.tube-downloads", name = "enabled", havingValue = "true")
public class KubernetesBatchClientConfig {

    /**
     * @param apiServer the API server base URL
     * @param caFile    the cluster CA bundle the API server's certificate chains to (blank
     *                  only for a plain-http test server)
     * @param tokenFile this pod's projected service-account token
     * @param timeoutMs the per-call timeout
     * @return the client
     * @throws Exception when the CA bundle cannot be read
     */
    @Bean
    public KubernetesBatchClient kubernetesBatchClient(
            @Value("${app.actions.tube-downloads.api-server:https://kubernetes.default.svc}") String apiServer,
            @Value("${app.actions.tube-downloads.ca-file:/var/run/secrets/kubernetes.io/serviceaccount/ca.crt}") String caFile,
            @Value("${app.actions.tube-downloads.token-file:/var/run/secrets/kubernetes.io/serviceaccount/token}") String tokenFile,
            @Value("${app.actions.tube-downloads.timeout-ms:10000}") long timeoutMs) throws Exception {
        HttpClient http = HttpClient.create().responseTimeout(Duration.ofMillis(timeoutMs));
        if (apiServer.startsWith("https://")) {
            if (caFile == null || caFile.isBlank()) {
                throw new IllegalStateException("app.actions.tube-downloads.ca-file must be set for an https API server");
            }
            SslContext ssl = SslContextBuilder.forClient().trustManager(new File(caFile)).build();
            http = http.secure(spec -> spec.sslContext(ssl));
        }
        WebClient client = WebClient.builder()
                .baseUrl(apiServer)
                .clientConnector(new ReactorClientHttpConnector(http))
                .build();
        return new KubernetesBatchClient(client, Path.of(tokenFile), Duration.ofMillis(timeoutMs));
    }
}
