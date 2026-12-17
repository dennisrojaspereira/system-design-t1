package br.com.technapratica.techshop.payments;

import br.com.technapratica.techshop.lab.LabSettings;
import br.com.technapratica.techshop.shared.Correlation;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StreamUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * API de ADMINISTRAÇÃO do processo fake-psp (painel de falhas, inspetor, reenvio de webhooks, reset).
 * Cobranças e estornos NÃO passam por aqui: vão pela camada anticorrupção ({@code payments.acl.PaymentGateway}).
 */
@Component
public class PspClient {

    private final RestClient.Builder builder;
    private final ObjectMapper om;
    private final LabSettings settings;
    private final String baseUrl;
    private final RestClient queryClient;

    public PspClient(RestClient.Builder builder, ObjectMapper om, LabSettings settings,
                     @Value("${techshop.psp.base-url}") String baseUrl) {
        this.builder = builder;
        this.om = om;
        this.settings = settings;
        this.baseUrl = baseUrl;
        this.queryClient = build(5000);
    }

    private RestClient build(int timeoutMs) {
        HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(1000)).build();
        JdkClientHttpRequestFactory f = new JdkClientHttpRequestFactory(http);
        f.setReadTimeout(Duration.ofMillis(timeoutMs));
        return builder.clone().baseUrl(baseUrl).requestFactory(f).build();
    }

    public Map<String, Object> adminSettings() {
        return call(() -> query("/admin/settings", new TypeReference<Map<String, Object>>() {}));
    }

    public Map<String, Object> updateAdminSettings(Map<String, Object> changes) {
        return call(() -> queryClient.put().uri("/admin/settings").body(changes).retrieve()
                .body(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() {}));
    }

    /** Inspetor: leitura de uma tabela do banco próprio do fake-psp (somente leitura, via API admin). */
    public Map<String, Object> adminTable(String name) {
        return call(() -> query("/admin/tables/" + name, new TypeReference<Map<String, Object>>() {}));
    }

    /** Reenvio manual de webhooks (controle didático: duplicado, fora de ordem, assinatura adulterada). */
    public Object adminResend(String path) {
        return call(() -> queryClient.post().uri(path).retrieve()
                .body(Object.class));
    }

    public List<Map<String, Object>> adminWebhooks() {
        return call(() -> query("/admin/webhooks", new TypeReference<List<Map<String, Object>>>() {}));
    }

    public void adminReset() {
        call(() -> queryClient.post().uri("/admin/reset").retrieve().toBodilessEntity());
    }

    private <T> T query(String uri, TypeReference<T> type) {
        return queryClient.get().uri(uri).header(Correlation.HEADER, Correlation.currentOrNew())
                .exchange((req, res) -> {
                    int s = res.getStatusCode().value();
                    String text = StreamUtils.copyToString(res.getBody(), StandardCharsets.UTF_8);
                    if (s >= 500) throw new PspExceptions.Unavailable("HTTP " + s);
                    if (s >= 400) throw new PspExceptions.Rejected("HTTP " + s + ": " + text);
                    return om.readValue(text, type);
                });
    }

    private <T> T call(java.util.function.Supplier<T> action) {
        try {
            return action.get();
        } catch (ResourceAccessException e) {
            Throwable t = e;
            while (t != null) {
                if (t instanceof HttpTimeoutException || t instanceof SocketTimeoutException) {
                    throw new PspExceptions.Timeout("sem resposta do PSP dentro do timeout");
                }
                if (t instanceof ConnectException) throw new PspExceptions.Unavailable("conexão recusada");
                t = t.getCause();
            }
            throw new PspExceptions.Unavailable("erro de I/O: " + e.getMessage());
        }
    }
}
