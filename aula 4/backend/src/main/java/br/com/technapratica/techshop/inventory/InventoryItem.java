package br.com.technapratica.techshop.inventory;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import java.time.Instant;

/** Entidade JPA usada nas estratégias OPTIMISTIC (@Version) e PESSIMISTIC (SELECT ... FOR UPDATE). */
@Entity
@Table(name = "inventory")
public class InventoryItem {
    @Id
    public String sku;
    public int available;
    @Version
    public long version;
    @Column(name = "updated_at")
    public Instant updatedAt;
}
