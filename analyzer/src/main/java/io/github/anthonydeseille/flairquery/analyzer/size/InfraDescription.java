package io.github.anthonydeseille.flairquery.analyzer.size;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Title and Markdown description of a sizing merge request, built only from {@code prove-infra}'s report. */
final class InfraDescription {

    private static final Map<String, String> RULES = Map.of(
            "CPU_THROTTLED", "CPU limit",
            "POOL_EXCEEDS_CONNECTIONS", "connection pool",
            "JVM_HEAP_TOO_LARGE", "JVM heap",
            "WORK_MEM_SPILLS", "work_mem",
            "SHARED_BUFFERS_SMALL", "shared_buffers",
            "REQUESTS_BELOW_USAGE", "requests");

    private InfraDescription() { }

    static String title(JsonNode report, Path overlay) {
        Set<String> what = new LinkedHashSet<>();
        Set<String> names = new LinkedHashSet<>();
        for (JsonNode f : report.path("accepted").path("files")) {
            what.add(RULES.getOrDefault(f.path("rule").asText(), f.path("rule").asText()));
            names.add(f.path("name").asText());
        }
        return "FlairQuery: right-size " + String.join(" and ", names) + " in " + overlay.getFileName() + " ("
                + String.join(", ", what) + ")";
    }

    static String body(JsonNode report, Path overlay, List<String> files) {
        List<JsonNode> accepted = new ArrayList<>();
        List<JsonNode> others = new ArrayList<>();
        for (JsonNode p : report.path("proofs")) (p.path("status").asText().equals("ACCEPTED") ? accepted : others).add(p);
        List<String> code = InfraMrCommand.texts(report.path("codeFixes"));

        StringBuilder md = new StringBuilder("> Opened by FlairQuery from sizing recommendations its prover accepted. It is never merged "
                + "automatically: a human review is required.\n\n");
        if (!code.isEmpty()) {
            md.append("**Merge it after the code fixes** ").append(String.join(", ", code.stream().map(c -> "`flairquery/" + c + "`").toList()))
                    .append(": it was measured on the application with them, and may be too small without.\n\n");
        }

        md.append("## Problem\n\n| Finding | Target | Measured |\n|---|---|---|\n");
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode p : accepted) {
            if (!seen.add(p.path("finding").asText())) continue;   // a further step of the same finding
            md.append("| ").append(p.path("rule").asText()).append(" | `").append(p.path("target").asText()).append("` | ")
                    .append(cell(p.path("title").asText())).append(" |\n");
        }

        md.append("\n## Change\n\n");
        for (JsonNode p : accepted) md.append("- ").append(p.path("change").asText()).append('\n');
        md.append("\nOne merge request for all of them: each was measured with the previous ones applied, so they are proven "
                + "together, in this order, not separately. Computed from the measurements by fixed rules, without an LLM.\n\nFiles:\n");
        for (String f : files) md.append("- `").append(f).append("`\n");

        md.append("\n## Proof\n\nReplayed by FlairQuery on a kind cluster, in a throw-away namespace: same data (profile ")
                .append(report.path("profile").asText()).append("), workloads restarted cold, ").append(report.path("rounds").asInt())
                .append(" timed load rounds per phase. The overlay with this change renders exactly the manifests proven.\n");
        for (JsonNode p : accepted) {
            md.append("\n**").append(cell(p.path("change").asText())).append("**\n\n| Check | | Detail |\n|---|---|---|\n");
            for (JsonNode c : p.path("report").path("checks")) {
                md.append("| ").append(c.path("check").asText()).append(" | ").append(c.path("passed").asBoolean() ? "✅" : "❌")
                        .append(" | ").append(cell(c.path("detail").asText())).append(" |\n");
            }
        }
        latency(md, accepted, report.path("control").path("p95RelativeDifference"));

        md.append("\n## Review notes\n\n- Measured on one kind node with a test load: the direction and the failures are proven, "
                + "check the absolute figures against your own traffic and nodes.\n");
        md.append("- Overlays built on this one inherit the change: render them too (a JSON patch by position, `env/3`, may then hit "
                + "another variable).\n");
        if (code.isEmpty()) {
            md.append("- Measured on the code as it is: a later code fix may make part of these resources unnecessary.\n");
        }
        Set<String> rules = new LinkedHashSet<>();
        boolean postgres = false;
        for (JsonNode p : accepted) {
            rules.add(p.path("rule").asText());
            postgres |= p.path("target").asText().startsWith("postgres:") && !p.path("rule").asText().equals("POOL_EXCEEDS_CONNECTIONS")
                    || p.path("target").asText().startsWith("Deployment/postgres/");
        }
        if (postgres) md.append("- Restarts PostgreSQL: plan the interruption.\n");
        if (rules.contains("POOL_EXCEEDS_CONNECTIONS")) {
            md.append("- Applying it is itself a rolling update: the old pods still hold their connections, the first new pod may be "
                    + "refused. If the rollout blocks, scale the workload down first (this transition was not replayed).\n");
        }
        if (rules.contains("REQUESTS_BELOW_USAGE")) {
            md.append("- Higher requests reserve more of the nodes: check the capacity left and the namespace's quota.\n");
        }
        List<String> left = InfraMrCommand.texts(report.path("accepted").path("findingsLeft"));
        if (!left.isEmpty()) md.append("- Still reported with this change: ").append(String.join("; ", left)).append(".\n");
        if (!others.isEmpty()) {
            md.append("\nNot included:\n");
            for (JsonNode p : others) {
                md.append("- ").append(p.path("rule").asText()).append(" `").append(p.path("target").asText()).append("`: ")
                        .append(p.path("status").asText()).append(", ").append(String.join("; ", InfraMrCommand.texts(p.path("reasons"))))
                        .append('\n');
            }
        }
        md.append("\n<sub>FlairQuery · overlay `").append(overlay).append("` · findings ")
                .append(String.join(", ", seen.stream().map(s -> "`" + s + "`").toList())).append("</sub>\n");
        return md.toString();
    }

    /** p95 per path: before the first accepted patch, after the last one. */
    private static void latency(StringBuilder md, List<JsonNode> accepted, JsonNode noise) {
        Map<String, Double> before = new LinkedHashMap<>();
        for (JsonNode r : accepted.get(0).path("report").path("latency")) {
            if (r.has("p95Before")) before.put(r.path("path").asText(), r.path("p95Before").asDouble());
        }
        md.append("\np95 per request, without any of the changes and with all of them (last column: how far apart the "
                + "unchanged configuration measured twice was):\n\n| Request | p95 | Noise |\n|---|---|---|\n");
        for (JsonNode r : accepted.get(accepted.size() - 1).path("report").path("latency")) {
            String path = r.path("path").asText();
            if (!before.containsKey(path) || !r.has("p95After")) continue;
            md.append("| `").append(cell(path)).append("` | ").append(String.format(Locale.ROOT, "%.0f → %.0f ms",
                            before.get(path) * 1000, r.path("p95After").asDouble() * 1000)).append(" | ")
                    .append(noise.has(path) ? Math.round(noise.path(path).asDouble() * 100) + " %" : "").append(" |\n");
        }
    }

    private static String cell(String s) {
        return s.replace("|", "\\|").replace("\n", " ");
    }
}
