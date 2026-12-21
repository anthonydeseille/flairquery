package io.github.anthonydeseille.flairquery.analyzer.size;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.anthonydeseille.flairquery.analyzer.mr.GitStack;
import io.github.anthonydeseille.flairquery.analyzer.mr.Tree;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * {@code mr-infra}: the merge request of an overlay's proven sizing patches ({@code prove-infra}'s output), written
 * like {@code mr}'s (dry run, then {@code publish}).
 *
 * <p>One merge request per overlay, not per patch: the patches were proven stacked, each measured with the previous
 * ones applied (a smaller heap was rejected without the larger CPU limit), so only the whole stack is proven. It adds
 * a Kustomize component holding the patches next to the overlay, and one line to the overlay; nothing existing is
 * rewritten. It is written only when the changed overlay renders exactly the manifests that were proven, and deferred
 * while proven code fixes were not part of the measurement (never size for waste).
 */
public final class InfraMrCommand {

    public static final String USAGE = "usage: mr-infra --proofs DIR --overlay DIR [--out target/mr-infra] "
            + "[--code-mrs target/mr] [--repo .] [--kubectl kubectl]";

    static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    static final String COMPONENT = "flairquery-sizing";
    private static final Pattern TOP_LEVEL = Pattern.compile("^[A-Za-z].*");

    private InfraMrCommand() { }

    public static int run(Map<String, String> opt) throws Exception {
        if (!opt.containsKey("proofs") || !opt.containsKey("overlay")) {
            System.err.println(USAGE);
            return 2;
        }
        Path proofs = Path.of(opt.get("proofs"));
        if (!Files.isRegularFile(proofs.resolve("report.json"))) {
            System.err.println("no " + proofs.resolve("report.json") + ": run prove-infra first");
            return 2;
        }
        Path repo = Path.of(opt.getOrDefault("repo", ".")).toAbsolutePath().normalize();
        Path overlay = repo.relativize(repo.resolve(opt.get("overlay")).normalize());
        if (overlay.startsWith("..") || overlay.getNameCount() < 2) {
            System.err.println("the overlay must be in a directory of the repository: " + opt.get("overlay"));
            return 2;
        }
        Path out = Path.of(opt.getOrDefault("out", "target/mr-infra"));
        Kube kube = new Kube(opt.getOrDefault("kubectl", "kubectl"), "none", out.resolve("kubectl.log"));
        ObjectNode e = plan(proofs, repo, overlay, out, codeFixes(opt.get("code-mrs")), dir -> InfraProver.kustomize(kube, dir));
        System.out.printf("%-10s %s: %s%n", e.path("decision").asText(), e.path("fix").asText(), e.path("why").asText());
        if (e.has("branch")) {
            System.out.println("           -> " + e.path("branch").asText() + "  \"" + e.path("title").asText() + "\"");
            System.out.println("1 merge request written to " + out + " (dry run: nothing pushed)");
        }
        return 0;
    }

    /** Renders an overlay ({@code kubectl kustomize}). */
    interface Renderer {
        String render(Path overlay) throws Exception;
    }

    /** Writes {@code index.json} and, when selected, the description and the patch; returns the index entry. */
    static ObjectNode plan(Path proofs, Path repo, Path overlay, Path out, List<String> codeMrs, Renderer renderer)
            throws Exception {
        JsonNode report = JSON.readTree(proofs.resolve("report.json").toFile());
        String fix = "infra-" + overlay.getFileName();
        ObjectNode e = JSON.createObjectNode().put("fix", fix);
        Files.createDirectories(out);
        Tree.delete(out.resolve(fix));      // never a stale merge request next to a new decision
        String[] decision = decide(report, codeMrs, proofs, repo, overlay, out, fix, renderer, e);
        e.put("decision", decision[0]).put("why", decision[1]);
        e.putArray("related");
        JSON.writeValue(out.resolve("index.json").toFile(), JSON.createArrayNode().add(e));
        return e;
    }

    private static String[] decide(JsonNode report, List<String> codeMrs, Path proofs, Path repo, Path overlay, Path out,
                                   String fix, Renderer renderer, ObjectNode e) throws Exception {
        JsonNode accepted = report.path("accepted");
        if (accepted.path("patches").isEmpty()) return new String[] {"NOT_PROVEN", "no accepted patch in " + proofs};
        if (!accepted.has("files") || !accepted.has("rendered")) {
            return new String[] {"NOT_PROVEN", "proofs of an earlier version, without the rendered manifests: run prove-infra again"};
        }
        List<String> measured = texts(report.path("codeFixes"));
        List<String> missing = codeMrs.stream().filter(f -> !measured.contains(f)).toList();
        if (!missing.isEmpty()) {
            return new String[] {"DEFERRED", "measured without proven code fixes " + missing
                    + ": run prove-infra again with them, never size for waste"};
        }

        Path top = overlay.getName(0);
        Path work = out.toAbsolutePath().resolve("work");
        try {
            Tree.delete(work);
            Tree.copy(repo.resolve(top), work.resolve("a").resolve(top));
            Tree.copy(repo.resolve(top), work.resolve("b").resolve(top));
            Path target = work.resolve("b").resolve(overlay);
            List<String> files;
            try {
                files = apply(proofs, accepted, target);
            } catch (InfraPatches.Unsupported x) {
                return new String[] {"UNSUPPORTED", x.getMessage()};
            }
            String proven = Files.readString(proofs.resolve(accepted.path("rendered").asText()));
            if (!documents(renderer.render(target)).equals(documents(proven))) {
                return new String[] {"NOT_PROVEN", "the changed overlay does not render the manifests that were proven "
                        + "(the overlay changed since?): run prove-infra again"};
            }
            Path dir = Files.createDirectories(out.resolve(fix));
            Path patch = dir.resolve(fix + ".patch");
            Files.writeString(patch, diff(work));
            try (GitStack stack = new GitStack(repo, top.toString(), work.resolve("check"))) {
                if (!stack.push(patch)) throw new IOException("the generated patch does not apply: " + patch);
            }
            String body = InfraDescription.body(report, overlay, files.stream().map(f -> overlay.resolve(f).toString()).toList());
            Files.writeString(dir.resolve("description.md"), body);
            // the patch's paths start at the repository's root (deploy/...), not at the application's directory
            e.put("branch", "flairquery/" + fix).put("patchRoot", ".").put("title", InfraDescription.title(report, overlay))
                    .put("description", dir.resolve("description.md").toString());
            return new String[] {"SELECTED", accepted.path("patches").size() + " patch(es) proven together, rendered "
                    + "manifests identical to the proven ones"};
        } finally {
            Tree.delete(work);
        }
    }

    /** Adds the component and its line in the overlay; returns the files changed, relative to the overlay. */
    private static List<String> apply(Path proofs, JsonNode accepted, Path overlay) throws IOException, InfraPatches.Unsupported {
        String name = COMPONENT;
        for (int n = 2; Files.exists(overlay.resolve(name)); n++) name = COMPONENT + "-" + n;   // an earlier sizing, merged
        Path kustomization = overlay.resolve("kustomization.yaml");
        Files.writeString(kustomization, addComponent(Files.readString(kustomization), name));
        Path component = Files.createDirectories(overlay.resolve(name));
        List<String> files = new ArrayList<>(List.of("kustomization.yaml", name + "/kustomization.yaml"));
        List<Object> patches = new ArrayList<>();
        for (JsonNode f : accepted.path("files")) {
            Path source = proofs.resolve(f.path("file").asText());
            String file = source.getFileName().toString();
            Files.copy(source, component.resolve(file));
            files.add(name + "/" + file);
            Map<String, Object> target = new LinkedHashMap<>();
            target.put("kind", f.path("kind").asText());
            target.put("name", f.path("name").asText());
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("path", file);
            p.put("target", target);
            patches.add(p);
        }
        Map<String, Object> k = new LinkedHashMap<>();
        k.put("apiVersion", "kustomize.config.k8s.io/v1alpha1");
        k.put("kind", "Component");
        k.put("patches", patches);
        Files.writeString(component.resolve("kustomization.yaml"), "# FlairQuery: sizing patches proven together by a replay, "
                + "in this order. Keep or remove them together.\n" + Yaml.write(k));
        return files;
    }

    /** The kustomization with one more component, applied last; everything else is kept as written. */
    static String addComponent(String yaml, String name) throws InfraPatches.Unsupported {
        List<String> lines = new ArrayList<>(Arrays.asList(yaml.stripTrailing().split("\n", -1)));
        int key = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).startsWith("components:")) key = i;
        }
        if (key < 0) {
            lines.add("components:");
            lines.add("  - " + name);
            return String.join("\n", lines) + "\n";
        }
        if (!lines.get(key).substring("components:".length()).replaceAll("#.*", "").isBlank()) {
            throw new InfraPatches.Unsupported("kustomization.yaml: components is not a block list, add " + name + " by hand");
        }
        int last = key;
        String indent = "  ";
        for (int i = key + 1; i < lines.size() && !TOP_LEVEL.matcher(lines.get(i)).matches(); i++) {
            String l = lines.get(i);
            if (l.strip().startsWith("- ")) {
                last = i;
                indent = l.substring(0, l.indexOf('-'));
            }
        }
        lines.add(last + 1, indent + "- " + name);
        return String.join("\n", lines) + "\n";
    }

    /** The YAML documents, whatever their order. */
    static List<String> documents(String yaml) {
        return Arrays.stream(yaml.split("(?m)^---\\s*$")).map(String::strip).filter(s -> !s.isEmpty()).sorted().toList();
    }

    /** {@code git diff} between {@code work/a} and {@code work/b}, with the usual a/ and b/ prefixes. */
    private static String diff(Path work) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder("git", "-c", "core.quotepath=off", "diff", "--no-index", "--no-prefix",
                "--no-color", "--no-ext-diff", "a", "b").directory(work.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        if (code != 1) throw new IOException("git diff failed or found no change (" + code + ")");   // 1: differences
        return out;
    }

    /** The code fixes {@code mr} selected (empty without {@code --code-mrs}). */
    private static List<String> codeFixes(String dir) throws IOException {
        if (dir == null) return List.of();
        Path index = Path.of(dir).resolve("index.json");
        if (!Files.isRegularFile(index)) throw new IOException("no " + index + ": run mr first, or leave --code-mrs out");
        List<String> names = new ArrayList<>();
        for (JsonNode e : JSON.readTree(index.toFile())) {
            if (e.path("decision").asText().equals("SELECTED")) names.add(e.path("fix").asText());
        }
        return names;
    }

    static List<String> texts(JsonNode array) {
        List<String> l = new ArrayList<>();
        array.forEach(x -> l.add(x.asText()));
        return l;
    }
}
