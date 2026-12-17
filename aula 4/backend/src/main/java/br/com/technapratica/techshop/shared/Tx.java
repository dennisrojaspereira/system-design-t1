package br.com.technapratica.techshop.shared;

import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.Supplier;

/** Transações explícitas: no laboratório queremos ver exatamente onde cada commit acontece. */
@Component
public class Tx {
    private final TransactionTemplate required;
    private final TransactionTemplate requiresNew;

    public Tx(PlatformTransactionManager tm) {
        this.required = new TransactionTemplate(tm);
        this.requiresNew = new TransactionTemplate(tm);
        this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public <T> T call(Supplier<T> work) {
        return required.execute(s -> work.get());
    }

    public void run(Runnable work) {
        required.executeWithoutResult(s -> work.run());
    }

    public <T> T callNew(Supplier<T> work) {
        return requiresNew.execute(s -> work.get());
    }

    /** Executa depois do COMMIT da transação corrente (ou já, se não houver transação). */
    public static void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() { action.run(); }
            });
        } else {
            action.run();
        }
    }
}
