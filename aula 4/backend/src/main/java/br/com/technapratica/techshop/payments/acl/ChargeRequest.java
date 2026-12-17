package br.com.technapratica.techshop.payments.acl;

/** Pedido de cobrança na linguagem do domínio. Cada adaptador traduz para o contrato do seu PSP. */
public record ChargeRequest(String reference, String customer, long amountCents, String currency, String description) {}
