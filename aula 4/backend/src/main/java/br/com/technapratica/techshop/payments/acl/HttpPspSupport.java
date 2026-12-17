package br.com.technapratica.techshop.payments.acl;

import br.com.technapratica.techshop.lab.LabSettings;
import br.com.technapratica.techshop.lab.S;
import br.com.technapratica.techshop.payments.PspExceptions;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.function.Supplier;

/**
 * Infraestrutura HTTP comum aos adaptadores: o timeout de leitura das cobranças vem do laboratório (psp.timeout_ms)
 * e falhas de rede viram as MESMAS exceções do domínio, seja qual for o provedor.
 */
abstract class HttpPspSupport {
    private final RestClient.Builder builder;
    private final LabSettings settings;
    private final String baseUrl;
    private volatile int clientTimeout = -1;
    private volatile RestClient client;
    protected final RestClient queryClient;

    protected HttpPspSupport(RestClient.Builder builder, LabSettings settings, String baseUrl) {
        this.builder = builder;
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

    protected RestClient paymentClient() {
        int t = settings.integer(S.PSP_TIMEOUT_MS);
        if (t != clientTimeout || client == null) {
            synchronized (this) {
                if (t != clientTimeout || client == null) {
                    client = build(t);
                    clientTimeout = t;
                }
            }
        }
        return client;
    }

    protected static <T> T call(Supplier<T> action) {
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
