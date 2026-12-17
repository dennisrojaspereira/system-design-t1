package br.com.technapratica.techshop.checkout;

import br.com.technapratica.techshop.lab.LabSettings;
import br.com.technapratica.techshop.lab.S;
import br.com.technapratica.techshop.lab.Timeline;
import br.com.technapratica.techshop.shared.ApiError;
import br.com.technapratica.techshop.shared.Hashing;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Idempotency-Key na API.
 * <ul>
 *   <li>Mesma chave + mesmo conteúdo + resultado definitivo → devolve a resposta gravada (sem executar de novo).</li>
 *   <li>Mesma chave + conteúdo diferente (fingerprint SHA-256 do corpo) → 422.</li>
 *   <li>Mesma chave chegando ao mesmo tempo → a segunda recebe 409 (a primeira ainda está em andamento).</li>
 *   <li>Resultado DESCONHECIDO (timeout no PSP) não é gravado como definitivo: a chave fica RETRYABLE e o retry
 *       retoma o MESMO recurso (resource_id). É seguro porque a chave enviada ao PSP também é estável.</li>
 * </ul>
 */
@Service
public class IdempotencyService {

    /** Resultado de uma operação: finalOutcome=false quando o retry ainda faz sentido. */
    public record ApiResult(int status, Object body, boolean finalOutcome, String resourceId) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper om;
    private final LabSettings settings;
    private final Timeline timeline;

    public IdempotencyService(JdbcTemplate jdbc, ObjectMapper om, LabSettings settings, Timeline timeline) {
        this.jdbc = jdbc;
        this.om = om;
        this.settings = settings;
        this.timeline = timeline;
    }

    public ResponseEntity<Object> execute(String scope, String key, Object request, Function<String, ApiResult> action) {
        if (!settings.bool(S.IDEMPOTENCY) || key == null || key.isBlank()) {
            ApiResult r = action.apply(null);
            return ResponseEntity.status(r.status()).body(r.body());
        }
        String fingerprint;
        try {
            fingerprint = Hashing.sha256(om.writeValueAsString(request));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        int claimed = jdbc.update("""
                insert into idempotency_keys(scope, idempotency_key, request_fingerprint, status) values (?,?,?, 'IN_PROGRESS')
                on conflict (scope, idempotency_key) do nothing
                """, scope, key, fingerprint);
        String resourceId = null;
        if (claimed == 0) {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    select request_fingerprint, status, resource_id, response_status, response_body::text as body,
                           updated_at < now() - interval '30 seconds' as stale
                    from idempotency_keys where scope = ? and idempotency_key = ?
                    """, scope, key);
            Map<String, Object> row = rows.get(0);
            if (!fingerprint.equals(row.get("request_fingerprint"))) {
                timeline.event("IDEMPOTENCY_CONFLICT", "checkout").error()
                        .title("Idempotency-Key reutilizada com outro conteúdo")
                        .detail("Chave " + key + ": fingerprint diferente → 422. A chave identifica UMA operação.").emit();
                return ResponseEntity.status(422).body(new ApiError("IDEMPOTENCY_KEY_REUSED",
                        "A mesma Idempotency-Key foi usada com um conteúdo diferente."));
            }
            String status = (String) row.get("status");
            resourceId = (String) row.get("resource_id");
            if ("COMPLETED".equals(status)) {
                timeline.event("IDEMPOTENT_REPLAY", "checkout").flow("checkout>postgres").order(resourceId)
                        .title("Resposta reaproveitada (Idempotency-Key)")
                        .detail("Chave " + key + " já tinha resultado definitivo. Nada foi executado de novo.").emit();
                try {
                    return ResponseEntity.status((Integer) row.get("response_status"))
                            .header("Idempotent-Replayed", "true")
                            .body(om.readTree((String) row.get("body")));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
            boolean stale = Boolean.TRUE.equals(row.get("stale"));
            String from = "RETRYABLE".equals(status) ? "RETRYABLE" : (stale ? "IN_PROGRESS" : null);
            int taken = from == null ? 0 : jdbc.update(
                    "update idempotency_keys set status = 'IN_PROGRESS', updated_at = now() where scope = ? and idempotency_key = ? and status = ?",
                    scope, key, from);
            if (taken == 0) {
                timeline.event("IDEMPOTENCY_IN_PROGRESS", "checkout").order(resourceId).warn()
                        .title("Requisição simultânea com a mesma chave")
                        .detail("Chave " + key + " está IN_PROGRESS → 409. Só uma execução por vez.").emit();
                return ResponseEntity.status(409).body(new ApiError("REQUEST_IN_PROGRESS",
                        "Uma requisição com esta Idempotency-Key ainda está em andamento."));
            }
            timeline.event("IDEMPOTENT_RETRY", "checkout").order(resourceId)
                    .title("Retry com a mesma Idempotency-Key")
                    .detail("Resultado anterior era desconhecido; retomando o mesmo recurso" + (resourceId == null ? "" : " " + resourceId.substring(0, 8))).emit();
        }
        try {
            ApiResult r = action.apply(resourceId);
            String body = om.writeValueAsString(r.body());
            if (r.finalOutcome()) {
                jdbc.update("""
                        update idempotency_keys set status = 'COMPLETED', response_status = ?, response_body = ?::jsonb,
                               resource_id = coalesce(?, resource_id), updated_at = now() where scope = ? and idempotency_key = ?
                        """, r.status(), body, r.resourceId(), scope, key);
            } else {
                jdbc.update("""
                        update idempotency_keys set status = 'RETRYABLE', resource_id = coalesce(?, resource_id), updated_at = now()
                        where scope = ? and idempotency_key = ?
                        """, r.resourceId(), scope, key);
            }
            return ResponseEntity.status(r.status()).header("Idempotency-Status", r.finalOutcome() ? "stored" : "retryable").body(r.body());
        } catch (RuntimeException e) {
            jdbc.update("update idempotency_keys set status = 'RETRYABLE', updated_at = now() where scope = ? and idempotency_key = ?", scope, key);
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
