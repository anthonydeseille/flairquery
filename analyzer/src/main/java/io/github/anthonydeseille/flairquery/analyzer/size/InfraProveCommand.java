package io.github.anthonydeseille.flairquery.analyzer.size;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * {@code prove-infra}: replays every sizing recommendation of an overlay on kind (phase 6, step 3), see
 * {@link InfraProver}.
 */
public final class InfraProveCommand {

    public static final String USAGE = "usage: prove-infra --overlay DIR --out DIR [--context kind-flairquery] "
            + "[--kubectl kubectl] [--namespace fq-prove] [--profile S] [--rounds 60] [--min-load 120] [--interval 10] "
            + "[--load-url http://demo-app:8080] [--finding ID[,ID...]] [--keep true] [--database postgres] [--repo .] "
            + "[--image FROM=TO[,FROM=TO...] --code-fixes NAME[,NAME...]]";

    private InfraProveCommand() { }

    public static int run(Map<String, String> opt) throws Exception {
        if (!opt.containsKey("overlay") || !opt.containsKey("out")) {
            System.err.println(USAGE);
            return 2;
        }
        Path repo = Path.of(opt.getOrDefault("repo", "."));
        Path overlay = Path.of(opt.get("overlay"));
        if (!Files.isRegularFile(overlay.resolve("kustomization.yaml"))) {
            System.err.println("not a Kustomize overlay: " + overlay);
            return 2;
        }
        String namespace = opt.getOrDefault("namespace", "fq-prove");
        if (!namespace.startsWith("fq-prove")) {
            // the namespace is deleted at the start and at the end: never one that holds anything else
            System.err.println("the replay namespace must start with fq-prove (it is deleted): " + namespace);
            return 2;
        }
        Set<String> only = opt.containsKey("finding")
                ? Arrays.stream(opt.get("finding").split(",")).map(String::strip).filter(s -> !s.isEmpty())
                        .collect(Collectors.toSet())
                : Set.of();
        Map<String, String> images = new java.util.LinkedHashMap<>();
        for (String i : list(opt.get("image"))) {
            int eq = i.indexOf('=');
            if (eq <= 0 || eq == i.length() - 1) {
                System.err.println("--image: FROM=TO expected, got " + i);
                return 2;
            }
            images.put(i.substring(0, eq), i.substring(eq + 1));
        }
        java.util.List<String> codeFixes = list(opt.get("code-fixes"));
        if (images.isEmpty() != codeFixes.isEmpty()) {
            System.err.println("--image and --code-fixes go together: the proofs say which code fixes the images contain");
            return 2;
        }
        InfraProver.Options o = new InfraProver.Options(repo, overlay, Path.of(opt.get("out")), namespace,
                opt.getOrDefault("profile", "S"), Integer.parseInt(opt.getOrDefault("rounds", "60")),
                Integer.parseInt(opt.getOrDefault("min-load", "120")),
                Integer.parseInt(opt.getOrDefault("interval", "10")), opt.getOrDefault("load-url", "http://demo-app:8080"),
                only, Boolean.parseBoolean(opt.getOrDefault("keep", "false")), opt.getOrDefault("database", "postgres"),
                images, codeFixes);
        return new InfraProver(o, opt.getOrDefault("kubectl", "kubectl"), opt.getOrDefault("context", "kind-flairquery")).run();
    }

    private static java.util.List<String> list(String csv) {
        return csv == null ? java.util.List.of()
                : Arrays.stream(csv.split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
    }
}
