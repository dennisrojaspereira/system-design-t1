package br.com.technapratica.techshop;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * TechShop — monólito modular da Aula 04.
 * Cada pacote é um módulo de domínio: checkout, orders, inventory, payments, wallet, ledger,
 * notifications, reconciliation. Os módulos conversam por serviços (síncrono) e por eventos no Kafka (assíncrono).
 */
@SpringBootApplication
@EnableScheduling
public class TechShopApplication {
    public static void main(String[] args) {
        SpringApplication.run(TechShopApplication.class, args);
    }
}
