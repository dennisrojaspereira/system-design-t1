package br.com.technapratica.techshop.payments;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
public class WebhookController {
    private final WebhookService service;

    public WebhookController(WebhookService service) {
        this.service = service;
    }

    /** O corpo é lido como String: a assinatura é calculada sobre os bytes exatos recebidos. */
    @PostMapping("/webhooks/psp")
    public ResponseEntity<Map<String, String>> receive(@RequestBody String body,
                                                       @RequestHeader(value = "PSP-Signature", required = false) String signature) {
        WebhookService.Result r = service.handle(body, signature);
        return ResponseEntity.status(r.httpStatus()).body(Map.of("result", r.result(), "message", r.message()));
    }
}
