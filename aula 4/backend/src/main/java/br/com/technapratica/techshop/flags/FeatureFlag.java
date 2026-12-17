package br.com.technapratica.techshop.flags;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import java.time.Instant;

@Entity
@Table(name = "feature_flags")
public class FeatureFlag {
    @Id
    @Column(name = "flag_key")
    public String key;
    public String description;
    public boolean enabled;
    @Column(name = "rollout_percent")
    public int rolloutPercent;
    @Column(name = "kill_switch")
    public boolean killSwitch;
    public String allowlist;
    @Version
    public long version;
    @Column(name = "updated_at")
    public Instant updatedAt;
}
