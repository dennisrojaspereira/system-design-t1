package br.com.technapratica.techshop.flags;

import br.com.technapratica.techshop.lab.Timeline;
import br.com.technapratica.techshop.shared.Hashing;
import br.com.technapratica.techshop.shared.NotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Feature flags com rollout percentual determinístico: bucket = crc32(flag + ":" + cliente) % 100.
 * O mesmo cliente cai sempre no mesmo bucket → a experiência não "pisca" entre versões.
 * Kill switch desliga para todos imediatamente; pedidos já criados guardam a versão com que nasceram.
 */
@Service
public class FeatureFlagService {
    public record Decision(String flag, String subject, boolean enabled, int bucket, String reason) {}

    private final FeatureFlagRepository repo;
    private final Timeline timeline;

    public FeatureFlagService(FeatureFlagRepository repo, Timeline timeline) {
        this.repo = repo;
        this.timeline = timeline;
    }

    public Decision evaluate(String key, String subject) {
        FeatureFlag f = repo.findById(key).orElse(null);
        int bucket = Hashing.bucket(key, subject);
        if (f == null) return new Decision(key, subject, false, bucket, "flag inexistente");
        if (f.killSwitch) return new Decision(key, subject, false, bucket, "kill switch acionado");
        if (!f.enabled) return new Decision(key, subject, false, bucket, "flag desligada");
        List<String> allow = Arrays.stream(f.allowlist.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
        if (allow.contains(subject)) return new Decision(key, subject, true, bucket, "cliente na lista de segmentação");
        boolean on = bucket < f.rolloutPercent;
        return new Decision(key, subject, on, bucket,
                "bucket " + bucket + (on ? " < " : " ≥ ") + "rollout " + f.rolloutPercent + "%");
    }

    public List<FeatureFlag> all() {
        return repo.findAll().stream().sorted((a, b) -> a.key.compareTo(b.key)).toList();
    }

    @Transactional
    public FeatureFlag update(String key, Map<String, Object> changes) {
        FeatureFlag f = repo.findById(key).orElseThrow(() -> new NotFoundException("Flag não encontrada: " + key));
        if (changes.containsKey("enabled")) f.enabled = Boolean.parseBoolean(changes.get("enabled").toString());
        if (changes.containsKey("killSwitch")) f.killSwitch = Boolean.parseBoolean(changes.get("killSwitch").toString());
        if (changes.containsKey("rolloutPercent")) {
            int p = Integer.parseInt(changes.get("rolloutPercent").toString());
            if (p < 0 || p > 100) throw new IllegalArgumentException("rolloutPercent deve estar entre 0 e 100");
            f.rolloutPercent = p;
        }
        if (changes.containsKey("allowlist")) f.allowlist = changes.get("allowlist").toString();
        f.updatedAt = Instant.now();
        repo.save(f);
        var ev = timeline.event("FLAG_CHANGED", "checkout").title("Feature flag " + key + " alterada")
                .detail("enabled=" + f.enabled + " · rollout=" + f.rolloutPercent + "% · killSwitch=" + f.killSwitch
                        + (f.allowlist.isBlank() ? "" : " · segmento=" + f.allowlist));
        if (f.killSwitch) ev.error();
        ev.emit();
        return f;
    }

    public Map<String, Object> matrix(List<String> subjects) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (FeatureFlag f : all()) {
            Map<String, Object> row = new LinkedHashMap<>();
            for (String s : subjects) row.put(s, evaluate(f.key, s));
            m.put(f.key, row);
        }
        return m;
    }
}
