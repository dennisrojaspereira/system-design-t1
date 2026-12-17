package br.com.technapratica.fakepsp;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * fake-psp — simulador de provedor de pagamentos (PSP) para a Aula 04.
 * Banco próprio, chave de idempotência própria, webhooks assinados com HMAC e falhas controláveis:
 * aprovar, recusar, atrasar a resposta, processar e descartar a resposta, ficar indisponível.
 */
@SpringBootApplication
public class FakePspApplication {
    public static void main(String[] args) {
        SpringApplication.run(FakePspApplication.class, args);
    }
}
