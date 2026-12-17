package br.com.technapratica.techshop.payments;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

@RestController
public class WebhookController {
    private final WebhookService service;

    public WebhookController(WebhookService service) {
        this.service = service;
    }

    /**
     * Uma rota por provedor: /webhooks/psp (PayFlow, rota original) e /webhooks/novapay.
     * O corpo é lido como String: a assinatura é calculada sobre os bytes exatos recebidos.
     */
    @PostMapping({"/webhooks/psp", "/webhooks/{provider}"})
    public ResponseEntity<Map<String, String>> receive(@PathVariable(required = false) String provider, @RequestBody String body,
                                                       @RequestHeader HttpHeaders headers) {
        Map<String, String> h = new HashMap<>();
        headers.forEach((k, v) -> h.put(k.toLowerCase(Locale.ROOT), v.isEmpty() ? null : v.get(0)));
        WebhookService.Result r = service.handle(provider == null ? "payflow" : provider, body, h);
        return ResponseEntity.status(r.httpStatus()).body(Map.of("result", r.result(), "message", r.message()));
    }
}
