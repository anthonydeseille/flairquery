package io.github.anthonydeseille.flairquery.analyzer.lint;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * {@code lint}: static EAGER analysis of an application's source tree (see {@link EagerLint}), before any
 * deployment. Warnings only: the runtime profile chooses the fix of a read association and the prover decides.
 * Writes {@code lint.json} (one entry per association left EAGER) and prints a summary.
 * {@code --fail-on never-read} exits 1 when an association is never read (for CI).
 */
public final class LintCommand {

    public static final String USAGE = "usage: lint --source DIR [--out DIR (default target/lint)] [--fail-on never-read]";

    private LintCommand() { }

    public static int run(Map<String, String> opt) throws Exception {
        if (!opt.containsKey("source")) {
            System.err.println(USAGE);
            return 2;
        }
        String failOn = opt.getOrDefault("fail-on", "none");
        if (!failOn.equals("none") && !failOn.equals("never-read")) {
            System.err.println("--fail-on: never-read or none");
            return 2;
        }
        Path source = Path.of(opt.get("source"));
        EagerLint lint = new EagerLint(source);
        List<EagerLint.Finding> findings = lint.run();
        Path out = Path.of(opt.getOrDefault("out", "target/lint"));
        Files.createDirectories(out);
        new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT)
                .writeValue(out.resolve("lint.json").toFile(), json(source, lint, findings));

        for (EagerLint.Finding f : findings) {
            System.out.printf("%-12s %-28s %s %s  %s:%d%n", f.verdict(), f.association(), f.annotation(),
                    f.explicit() ? "fetch = EAGER" : "EAGER by JPA default", f.declaration().file(), f.declaration().line());
            for (EagerLint.Site r : f.reads()) System.out.printf("    read at %s:%d  %s%n", r.file(), r.line(), r.detail());
            for (EagerLint.Site u : f.undetermined()) System.out.printf("    %s:%d  %s%n", u.file(), u.line(), u.detail());
            if (!f.sameGetter().isEmpty() && !f.reads().isEmpty()) {
                System.out.println("    " + f.getter() + "() is also declared by " + String.join(", ", f.sameGetter())
                        + ": some reads may be theirs");
            }
            System.out.println("    -> " + f.candidateFix());
        }
        long never = findings.stream().filter(f -> f.verdict() == EagerLint.Verdict.NEVER_READ).count();
        System.out.printf("%d entit%s, %d association(s) left EAGER: %d never read, %d read, %d undetermined -> %s%n",
                lint.entities().size(), lint.entities().size() == 1 ? "y" : "ies", findings.size(), never,
                findings.stream().filter(f -> f.verdict() == EagerLint.Verdict.READ).count(),
                findings.stream().filter(f -> f.verdict() == EagerLint.Verdict.UNDETERMINED).count(),
                out.resolve("lint.json"));
        return failOn.equals("never-read") && never > 0 ? 1 : 0;
    }

    static ObjectNode json(Path source, EagerLint lint, List<EagerLint.Finding> findings) {
        ObjectMapper m = new ObjectMapper();
        ObjectNode root = m.createObjectNode();
        root.put("source", source.toString());
        root.put("rule", "EAGER_TO_ONE");
        ArrayNode entities = root.putArray("entities");
        lint.entities().forEach(entities::add);
        ArrayNode list = root.putArray("findings");
        for (EagerLint.Finding f : findings) {
            ObjectNode o = list.addObject();
            o.put("id", f.id()).put("association", f.association()).put("verdict", f.verdict().name())
                    .put("annotation", f.annotation()).put("fetch", f.explicit() ? "EAGER (explicit)" : "EAGER (JPA default)")
                    .put("inverseOneToOne", f.inverse()).put("target", f.target())
                    .put("runtimeKind", "USELESS_EAGER").put("candidateFix", f.candidateFix());
            site(o.putObject("declaration"), f.declaration());
            ArrayNode reads = o.putArray("reads");
            f.reads().forEach(r -> site(reads.addObject(), r));
            ArrayNode und = o.putArray("undetermined");
            f.undetermined().forEach(u -> site(und.addObject(), u));
            ArrayNode same = o.putArray("getterAlsoDeclaredBy");
            f.sameGetter().forEach(same::add);
        }
        return root;
    }

    private static void site(ObjectNode o, EagerLint.Site s) {
        o.put("file", s.file()).put("line", s.line()).put("detail", s.detail());
    }
}
