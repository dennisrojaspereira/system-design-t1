package br.com.technapratica.techshop.scenarios;

import br.com.technapratica.techshop.lab.S;
import br.com.technapratica.techshop.support.LabTestBase;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

/** LAB 02 e LAB 08: disputa pela última unidade e gasto concorrente da carteira. */
@Tag("concurrency")
class ConcurrencyTest extends LabTestBase {

    @ParameterizedTest(name = "estratégia {0}: 8 compras simultâneas, 1 unidade, 1 venda")
    @ValueSource(strings = {"ATOMIC", "OPTIMISTIC", "PESSIMISTIC"})
    void lastUnitIsSoldOnlyOnce(String strategy) throws Exception {
        settings.set(S.INVENTORY_STRATEGY, strategy);
        List<ResponseEntity<Map<String, Object>>> results = concurrently(8, i -> checkout(i % 2 == 0 ? "lia" : "rafa", "HEADPHONE-001", key("race")));

        long confirmed = results.stream().filter(r -> "CONFIRMED".equals(r.getBody().get("status"))).count();
        assertThat(confirmed).as("pedidos confirmados").isEqualTo(1);
        assertThat(jdbc.queryForObject("select available from inventory where sku = 'HEADPHONE-001'", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("""
                select count(*) from inventory_reservations where sku = 'HEADPHONE-001' and status in ('RESERVED','CONFIRMED')
                """, Integer.class)).isEqualTo(1);
        assertThat(PSP.approvedCharges()).as("cobranças no PSP").isEqualTo(1);
    }

    @Test
    void naiveSelectThenUpdateOversells() {
        // Modo didático: a barreira da corrida garante que as duas transações leiam estoque=1 antes de gravar.
        settings.set(S.INVENTORY_STRATEGY, "NAIVE");
        Map<String, Object> race = post("/api/lab/race", Map.of(), null).getBody();
        assertThat(((Number) race.get("activeReservations")).intValue()).as("reservas para 1 unidade").isEqualTo(2);
    }

    @Test
    void walletNeverSpendsMoreThanBalance() throws Exception {
        // Rafa tem R$ 500,00; 7 compras simultâneas de R$ 100,00 → no máximo 5 passam.
        Map<String, Object> r = post("/api/lab/wallet-burst", Map.of("customerId", "rafa", "count", 7), null).getBody();
        assertThat(((Number) r.get("confirmed")).intValue()).isEqualTo(5);
        assertThat(((Number) r.get("rejected")).intValue()).isEqualTo(2);
        drainEvents(() -> balance("rafa") == 0);
        assertThat(held("rafa")).isZero();
        assertThat(merchant()).isEqualTo(50000);
        assertThat(ledgerImbalance()).isZero();
    }

    private <T> List<T> concurrently(int n, java.util.function.IntFunction<T> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        List<CompletableFuture<T>> fs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int idx = i;
            fs.add(CompletableFuture.supplyAsync(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return task.apply(idx);
            }, pool));
        }
        start.countDown();
        List<T> out = fs.stream().map(CompletableFuture::join).toList();
        pool.shutdown();
        return out;
    }
}
