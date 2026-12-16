package br.com.technapratica.techshop.inventory;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Torna a corrida determinística: as duas requisições de uma mesma "corrida" (cabeçalho X-Lab-Race)
 * esperam uma pela outra entre o SELECT e o UPDATE. Sem isso a falha só apareceria às vezes.
 */
@Component
public class RaceGate {
    private final Map<String, CountDownLatch> gates = new ConcurrentHashMap<>();

    public void prepare(String raceId, int parties) {
        gates.put(raceId, new CountDownLatch(parties));
    }

    /** @return true se todos chegaram; false se esperou até o limite (outra requisição não veio ou está bloqueada). */
    public boolean await(String raceId) {
        if (raceId == null) return true;
        CountDownLatch latch = gates.computeIfAbsent(raceId, k -> new CountDownLatch(2));
        latch.countDown();
        try {
            return latch.await(1500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public void clear() {
        gates.clear();
    }
}
