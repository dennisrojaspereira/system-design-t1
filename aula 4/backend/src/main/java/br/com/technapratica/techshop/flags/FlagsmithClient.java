package br.com.technapratica.techshop.flags;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.BufferingClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.util.StreamUtils;
import org.springframework.web.client.RestClient;

import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Cliente do Flagsmith (self-hosted no Compose). Duas partes:
 * <ul>
 *   <li><b>Avaliação</b> (o que o checkout usa): {@code GET /api/v1/identities/?identifier=<cliente>} com a chave do ambiente.
 *       O Flagsmith decide a variante da flag multivariada {@code psp_provider} por hash do cliente: o mesmo cliente
 *       sempre cai no mesmo lado, e quem está nos 20% continua dentro quando o rollout sobe para 50%.</li>
 *   <li><b>Administração</b> (só laboratório): cria organização, projeto, ambiente e flag na primeira subida e permite
 *       mudar a porcentagem pela interface do laboratório. Em produção isso é feito na interface do Flagsmith.</li>
 * </ul>
 */
@Component
public class FlagsmithClient {
    private static final Logger log = LoggerFactory.getLogger(FlagsmithClient.class);
    public static final String PSP_FLAG = "psp_provider";
    public static final String NEW_PROVIDER = "novapay";
    public static final String BASE_PROVIDER = "payflow";

    public record Evaluation(boolean enabled, String value) {}

    public record Rollout(boolean enabled, double percent, String control, String variant) {}

    public static class Unavailable extends RuntimeException {
        public Unavailable(String m) { super(m); }
    }

    private final ObjectMapper om;
    private final String url;
    private final boolean bootstrap;
    private final String email;
    private final String password;
    private final RestClient client;

    private final String configuredKey;
    private volatile String environmentKey;
    private volatile String token;
    private volatile int featureStateId = -1;
    private volatile int variantOptionId = -1;
    private volatile int variantStateId = -1;
    private volatile String lastError;

    public FlagsmithClient(ObjectMapper om, RestClient.Builder builder,
                           @Value("${techshop.flagsmith.url:}") String url,
                           @Value("${techshop.flagsmith.environment-key:}") String environmentKey,
                           @Value("${techshop.flagsmith.bootstrap:true}") boolean bootstrap,
                           @Value("${techshop.flagsmith.admin-email:professor@techshop.local}") String email,
                           @Value("${techshop.flagsmith.admin-password:Aula04-Lab!2026}") String password) {
        this.om = om;
        this.url = url == null ? "" : url.replaceAll("/+$", "");
        this.environmentKey = environmentKey == null || environmentKey.isBlank() ? null : environmentKey;
        this.configuredKey = this.environmentKey;
        this.bootstrap = bootstrap;
        this.email = email;
        this.password = password;
        HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofMillis(800)).build();
        JdkClientHttpRequestFactory f = new JdkClientHttpRequestFactory(http);
        f.setReadTimeout(Duration.ofMillis(1500));
        // Buffering: envia Content-Length. Sem isso o cliente do JDK manda o corpo "chunked" e o Django do Flagsmith lê vazio.
        this.client = this.url.isEmpty() ? null : builder.clone().baseUrl(this.url + "/api/v1")
                .requestFactory(new BufferingClientHttpRequestFactory(f)).build();
    }

    public boolean configured() {
        return client != null;
    }

    public boolean ready() {
        return client != null && environmentKey != null;
    }

    public boolean adminReady() {
        return ready() && token != null && featureStateId > 0;
    }

    public String url() {
        return url;
    }

    public String lastError() {
        return lastError;
    }

    // ------------------------------------------------------------------ avaliação

    /** Valor da flag para uma identidade. Lança {@link Unavailable} se o Flagsmith não responder. */
    public Evaluation evaluate(String feature, String identity) {
        if (!ready()) throw new Unavailable(configured() ? "Flagsmith ainda não inicializado" : "Flagsmith não configurado");
        try {
            JsonNode r = get("/identities/?identifier=" + URLEncoder.encode(identity, StandardCharsets.UTF_8), environmentKey, true);
            for (JsonNode f : r.path("flags")) {
                if (feature.equals(f.path("feature").path("name").asText())) {
                    return new Evaluation(f.path("enabled").asBoolean(), f.path("feature_state_value").asText(null));
                }
            }
            throw new Unavailable("flag " + feature + " não existe no ambiente");
        } catch (Unavailable e) {
            invalidateIfStale(e);
            throw e;
        } catch (Exception e) {
            throw new Unavailable(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** Flagsmith recriado (volume novo): chave e ids antigos dão 4xx. Esquece tudo e refaz o bootstrap. */
    private void invalidateIfStale(Unavailable e) {
        String m = String.valueOf(e.getMessage());
        if (m.contains("HTTP 401") || m.contains("HTTP 403") || m.contains("HTTP 404") || m.contains("não existe no ambiente")) {
            token = null;
            featureStateId = -1;
            if (configuredKey == null) environmentKey = null;
            log.info("Flagsmith: configuração em cache inválida ({}); refazendo o bootstrap", m);
        }
    }

    // ------------------------------------------------------------------ administração (laboratório)

    public Rollout rollout() {
        if (!adminReady()) throw new Unavailable("Flagsmith ainda não inicializado");
        JsonNode fs;
        try {
            fs = get("/environments/" + environmentKey + "/featurestates/" + featureStateId + "/", token, false);
        } catch (Unavailable e) {
            invalidateIfStale(e);
            throw e;
        }
        double pct = 0;
        for (JsonNode mv : fs.path("multivariate_feature_state_values")) pct += mv.path("percentage_allocation").asDouble();
        return new Rollout(fs.path("enabled").asBoolean(), pct, fs.path("feature_state_value").asText(BASE_PROVIDER), NEW_PROVIDER);
    }

    /** Muda a porcentagem do NovaPay e/ou liga e desliga a flag (desligada = todos no provedor padrão). */
    public synchronized Rollout setRollout(Double percent, Boolean enabled) {
        Rollout current = rollout();
        double pct = percent == null ? current.percent() : Math.max(0, Math.min(100, percent));
        boolean on = enabled == null ? current.enabled() : enabled;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", featureStateId);
        body.put("enabled", on);
        body.put("feature_state_value", BASE_PROVIDER);
        body.put("multivariate_feature_state_values", List.of(Map.of(
                "id", variantStateId, "multivariate_feature_option", variantOptionId, "percentage_allocation", pct)));
        send("PUT", "/environments/" + environmentKey + "/featurestates/" + featureStateId + "/", body, token);
        log.info("Flagsmith: {} → {}% NovaPay, flag {}", PSP_FLAG, pct, on ? "ligada" : "desligada");
        return rollout();
    }

    /** Cria (ou encontra) usuário, organização, projeto, ambiente e a flag. Idempotente; repete até o Flagsmith subir. */
    @Scheduled(fixedDelay = 5000, initialDelay = 1000)
    void ensureBootstrap() {
        if (client == null || !bootstrap || adminReady()) return;
        try {
            send("POST", "/auth/users/", Map.of("email", email, "password", password, "re_password", password,
                    "first_name", "Professor", "last_name", "TechShop"), null, true);
            token = send("POST", "/auth/login/", Map.of("email", email, "password", password), null).path("key").asText();
            int org = findOrCreate("/organisations/", "TechShop", Map.of("name", "TechShop"));
            int project = findOrCreate("/projects/?organisation=" + org, "Checkout", Map.of("name", "Checkout", "organisation", org), "/projects/");
            JsonNode env = null;
            for (JsonNode e : items(get("/environments/?project=" + project, token, false))) {
                if ("Laboratorio".equals(e.path("name").asText())) env = e;
            }
            if (env == null) env = send("POST", "/environments/", Map.of("name", "Laboratorio", "project", project), token);
            String key = env.path("api_key").asText();

            int feature = -1;
            for (JsonNode f : items(get("/projects/" + project + "/features/?search=" + PSP_FLAG, token, false))) {
                if (PSP_FLAG.equals(f.path("name").asText())) feature = f.path("id").asInt();
            }
            if (feature < 0) {
                feature = send("POST", "/projects/" + project + "/features/", Map.of(
                        "name", PSP_FLAG, "type", "MULTIVARIATE", "default_enabled", true, "initial_value", BASE_PROVIDER,
                        "description", "Qual PSP atende o cliente. Controle = payflow; variante novapay recebe a porcentagem configurada.",
                        "multivariate_options", List.of(Map.of("type", "unicode", "string_value", NEW_PROVIDER,
                                "default_percentage_allocation", 0))), token).path("id").asInt();
            }
            JsonNode fs = items(get("/environments/" + key + "/featurestates/?feature=" + feature, token, false)).get(0);
            JsonNode mv = fs.path("multivariate_feature_state_values").get(0);
            variantStateId = mv.path("id").asInt();
            variantOptionId = mv.path("multivariate_feature_option").asInt();
            featureStateId = fs.path("id").asInt();
            environmentKey = key;
            lastError = null;
            log.info("Flagsmith pronto: ambiente {} · flag {} (estado {})", key, PSP_FLAG, featureStateId);
        } catch (Exception e) {
            lastError = e.getMessage();
            log.info("Flagsmith ainda não disponível ({}); nova tentativa em 5 s", e.getMessage());
        }
    }

    private int findOrCreate(String listUri, String name, Map<String, Object> body) {
        return findOrCreate(listUri, name, body, listUri);
    }

    private int findOrCreate(String listUri, String name, Map<String, Object> body, String createUri) {
        for (JsonNode n : items(get(listUri, token, false))) {
            if (name.equals(n.path("name").asText())) return n.path("id").asInt();
        }
        return send("POST", createUri, body, token).path("id").asInt();
    }

    // ------------------------------------------------------------------ HTTP

    /** Algumas listas da API admin são paginadas ({"results": [...]}) e outras não. */
    private static JsonNode items(JsonNode n) {
        return n.isArray() ? n : n.path("results");
    }

    private JsonNode get(String uri, String credential, boolean environment) {
        return client.get().uri(uri)
                .headers(h -> {
                    if (environment) h.set("X-Environment-Key", credential);
                    else h.set("Authorization", "Token " + credential);
                })
                .exchange((req, res) -> {
                    String text = StreamUtils.copyToString(res.getBody(), StandardCharsets.UTF_8);
                    if (res.getStatusCode().isError()) throw new Unavailable("Flagsmith HTTP " + res.getStatusCode().value() + ": " + text);
                    return om.readTree(text);
                });
    }

    private JsonNode send(String method, String uri, Object body, String tokenOrNull) {
        return send(method, uri, body, tokenOrNull, false);
    }

    private JsonNode send(String method, String uri, Object body, String tokenOrNull, boolean tolerateClientError) {
        RestClient.RequestBodySpec spec = client.method(org.springframework.http.HttpMethod.valueOf(method)).uri(uri);
        if (tokenOrNull != null) spec.header("Authorization", "Token " + tokenOrNull);
        return spec.body(body).exchange((req, res) -> {
            String text = StreamUtils.copyToString(res.getBody(), StandardCharsets.UTF_8);
            int s = res.getStatusCode().value();
            if (s >= 400 && !(tolerateClientError && s < 500)) throw new Unavailable("Flagsmith HTTP " + s + ": " + text);
            return text.isBlank() ? om.createObjectNode() : om.readTree(text);
        });
    }
}
