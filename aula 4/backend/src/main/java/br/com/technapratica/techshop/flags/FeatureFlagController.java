package br.com.technapratica.techshop.flags;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/flags")
public class FeatureFlagController {
    private final FeatureFlagService flags;

    public FeatureFlagController(FeatureFlagService flags) {
        this.flags = flags;
    }

    @GetMapping
    public List<FeatureFlag> all() {
        return flags.all();
    }

    @PutMapping("/{key}")
    public FeatureFlag update(@PathVariable String key, @RequestBody Map<String, Object> changes) {
        return flags.update(key, changes);
    }

    @GetMapping("/evaluate")
    public FeatureFlagService.Decision evaluate(@RequestParam String flag, @RequestParam String subject) {
        return flags.evaluate(flag, subject);
    }

    /** Matriz de decisão para vários clientes (os 2 da história + 20 simulados para ver o percentual). */
    @GetMapping("/matrix")
    public Map<String, Object> matrix(@RequestParam(defaultValue = "lia,rafa") String subjects) {
        return flags.matrix(Arrays.stream(subjects.split(",")).map(String::trim).toList());
    }
}
