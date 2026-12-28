package com.lavendercode.core.config;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

import java.util.Collections;
import java.util.List;
import java.util.Map;

public record LlmConfig(
    @JsonProperty("providers")
    @NotNull
    @Valid
    List<ProviderConfig> providers,

    @JsonProperty("options")
    Options options,

    @JsonProperty("verification")
    VerificationConfig verification,

    @JsonProperty("subagent_models")
    Map<String, String> subagentModels
) {
    public LlmConfig(List<ProviderConfig> providers, Options options) {
        this(providers, options, null, Map.of());
    }

    public LlmConfig {
        if (options == null) {
            options = new Options();
        }
        providers = providers == null ? List.of() : List.copyOf(providers);
        subagentModels = subagentModels == null ? Map.of() : Map.copyOf(subagentModels);
        for (var route : subagentModels.entrySet()) {
            String target = route.getValue();
            if (!route.getKey().matches("[a-zA-Z0-9_-]+") || "inherit".equals(route.getKey())
                    || target.isBlank() || providers.stream().filter(p -> target.equals(p.name())).count() != 1) {
                throw new IllegalArgumentException("subagent_models 需要唯一且已配置的 provider 名称 " + target);
            }
        }
    }

    /** Provider implementations use the first entry. Keep all explicitly mapped targets available. */
    public LlmConfig withPrimary(ProviderConfig selected) {
        int index = providers.indexOf(selected);
        if (index < 0) throw new IllegalArgumentException("未配置所选 provider");
        if (index == 0) return this;
        var ordered = new java.util.ArrayList<>(providers);
        ordered.add(0, ordered.remove(index));
        return new LlmConfig(ordered, options, verification, subagentModels);
    }

    /** Returns an unmodifiable view of the providers list. */
    public List<ProviderConfig> providers() {
        return Collections.unmodifiableList(providers);
    }
}
