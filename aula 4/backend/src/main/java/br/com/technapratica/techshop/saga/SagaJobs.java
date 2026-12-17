package br.com.technapratica.techshop.saga;

import br.com.technapratica.techshop.inventory.InventoryService;
import br.com.technapratica.techshop.orders.OrderLifecycle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** Jobs de tempo: expiração de reservas (TTL) e recuperação de sagas orquestradas. */
@Component
public class SagaJobs {
    private static final Logger log = LoggerFactory.getLogger(SagaJobs.class);

    private final InventoryService inventory;
    private final OrderLifecycle lifecycle;
    private final Orchestrator orchestrator;
    private final boolean enabled;

    public SagaJobs(InventoryService inventory, OrderLifecycle lifecycle, Orchestrator orchestrator,
                    @Value("${techshop.jobs.enabled}") boolean enabled) {
        this.inventory = inventory;
        this.lifecycle = lifecycle;
        this.orchestrator = orchestrator;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 1000, initialDelay = 4000)
    void expireReservations() {
        if (!enabled) return;
        for (UUID orderId : inventory.dueReservations()) {
            try {
                lifecycle.expire(orderId);
            } catch (Exception e) {
                log.warn("Falha ao expirar reserva do pedido {}: {}", orderId, e.getMessage());
            }
        }
    }

    /** Depois de um restart, sagas que ficaram no meio do caminho são retomadas. */
    @EventListener(ApplicationReadyEvent.class)
    void recoverOnStartup() {
        if (!enabled) return;
        Thread.ofPlatform().name("saga-recovery").start(() -> {
            try {
                Thread.sleep(3000);
                int n = orchestrator.recover("reinicialização da aplicação", 0);
                if (n > 0) log.info("{} saga(s) retomada(s) após o restart", n);
            } catch (Exception e) {
                log.warn("Recuperação de sagas falhou: {}", e.getMessage());
            }
        });
    }

    @Scheduled(fixedDelay = 10000, initialDelay = 30000)
    void recoverStuck() {
        if (!enabled) return;
        try {
            orchestrator.recover("job periódico", 45);
        } catch (Exception e) {
            log.warn("Recuperação periódica falhou: {}", e.getMessage());
        }
    }
}
