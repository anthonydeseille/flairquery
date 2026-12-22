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
 *
 * <p>With {@code --base DIR} (the same application before the change, e.g. the pull request's base checked out
 * in a worktree), only what the change does is reported ({@link LintDiff}): {@code lint-diff.json} and
 * {@code lint-diff.md}; {@code --fail-on never-read} then exits 1 on a warning only. {@code --format github} prints
 * GitHub Actions annotations ({@code ::warning file=...}) with file paths relative to the working directory.</p>
 *
 * <p>With {@code --endpoint "GET /books"} (or {@code all}), the question is asked per endpoint, see
 * {@link EndpointLintCommand}.</p>
 */
public final class LintCommand {

    public static final String USAGE = "usage: lint --source DIR [--base DIR] [--out DIR (default target/lint)] [--fail-on never-read]"
            + " [--format text|github] [--classpath JARS|FILE] [--endpoint \"GET /books\"|all [--agent URL]]";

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
        String format = opt.getOrDefault("format", "text");
        if (!format.equals("text") && !format.equals("github")) {
            System.err.println("--format: text or github");
            return 2;
        }
        Path source = Path.of(opt.get("source"));
        if (opt.containsKey("endpoint")) {
            if (opt.containsKey("base")) {
                System.err.println("--endpoint and --base cannot be combined");
                return 2;
            }
            return EndpointLintCommand.run(source, opt, failOn);
        }
        if (opt.containsKey("base")) return diff(source, Path.of(opt.get("base")), opt, failOn, format);
        EndpointLint lint = new EndpointLint(source, EndpointLintCommand.jars(opt.get("classpath")));
        List<EagerLint.Finding> findings = lint.application();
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

    static int diff(Path source, Path base, Map<String, String> opt, String failOn, String format) throws Exception {
        List<Path> jars = EndpointLintCommand.jars(opt.get("classpath"));
        EndpointLint after = new EndpointLint(source, jars);
        EndpointLint before = new EndpointLint(base, jars);
        List<EagerLint.Finding> head = after.application();
        List<LintDiff.Change> changes = LintDiff.compare(before.application(), head, before.run(), after.run());
        Path out = Path.of(opt.getOrDefault("out", "target/lint"));
        Files.createDirectories(out);
        ObjectMapper m = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
        ArrayNode list = m.createArrayNode();
        for (LintDiff.Change c : changes) {
            ObjectNode o = list.addObject();
            o.put("kind", c.kind().name()).put("level", c.warning() ? "warning" : "notice")
                    .put("association", c.association())
                    .put("before", c.before() == null ? null : c.before().name())
                    .put("after", c.after() == null ? null : c.after().name()).put("message", c.message());
            if (c.site() != null) site(o.putObject("site"), c.site());
            ObjectNode e = o.putObject("endpoints");
            c.endpoints().forEach((k, v) -> e.put(k, v.name()));
        }
        m.writeValue(out.resolve("lint-diff.json").toFile(), list);
        String prefix = prefix(source);
        Files.writeString(out.resolve("lint-diff.md"), markdown(changes, head, prefix));

        long warnings = changes.stream().filter(LintDiff.Change::warning).count();
        for (LintDiff.Change c : changes) {
            String level = c.warning() ? "warning" : "notice";
            if (format.equals("github")) {
                StringBuilder cmd = new StringBuilder("::" + level + " ");
                if (c.site() != null) {
                    cmd.append("file=").append(property(prefix + c.site().file())).append(",line=").append(c.site().line()).append(',');
                }
                cmd.append("title=").append(property("FlairQuery lint: " + c.kind().name().toLowerCase(java.util.Locale.ROOT)
                        .replace('_', ' '))).append("::").append(data(c.message()));
                System.out.println(cmd);
            } else {
                System.out.printf("%-7s %-17s %s%s%n", level.toUpperCase(java.util.Locale.ROOT), c.kind(),
                        c.message().replace("\n", "\n                          "),
                        c.site() == null ? "" : "  (" + prefix + c.site().file() + ":" + c.site().line() + ")");
            }
        }
        System.out.printf("lint, changes only: %d warning(s), %d notice(s); %d association(s) left EAGER after the change -> %s%n",
                warnings, changes.size() - warnings, head.size(), out.resolve("lint-diff.md"));
        return failOn.equals("never-read") && warnings > 0 ? 1 : 0;
    }

    static String markdown(List<LintDiff.Change> changes, List<EagerLint.Finding> head, String prefix) {
        StringBuilder md = new StringBuilder("### FlairQuery lint: EAGER associations\n\n");
        if (changes.isEmpty()) {
            md.append("No change to the EAGER associations.");
        } else {
            md.append("| | Change | Association | Where | Detail |\n|---|---|---|---|---|\n");
            for (LintDiff.Change c : changes) {
                md.append("| ").append(c.warning() ? "⚠️" : "ℹ️").append(" | ").append(c.kind()).append(" | `")
                        .append(c.association()).append("` | ")
                        .append(c.site() == null ? "" : "`" + prefix + c.site().file() + ":" + c.site().line() + "`")
                        .append(" | ").append(c.message().replace("|", "\\|").replace("\n", "<br>")).append(" |\n");
            }
        }
        md.append("\n\n").append(head.size()).append(" association(s) left EAGER after the change (")
                .append(head.stream().filter(f -> f.verdict() == EagerLint.Verdict.NEVER_READ).count())
                .append(" never read). Static analysis, warnings only: the runtime profile chooses the fix and the"
                        + " prover decides.\n");
        return md.toString();
    }

    /** The source directory relative to the working directory (the repository root in CI), with a trailing slash. */
    static String prefix(Path source) {
        Path cwd = Path.of("").toAbsolutePath().normalize();
        Path abs = source.toAbsolutePath().normalize();
        if (!abs.startsWith(cwd) || abs.equals(cwd)) return "";
        return cwd.relativize(abs).toString().replace('\\', '/') + "/";
    }

    static String data(String s) {
        return s.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A");
    }

    static String property(String s) {
        return data(s).replace(":", "%3A").replace(",", "%2C");
    }

    static ObjectNode json(Path source, EndpointLint lint, List<EagerLint.Finding> findings) {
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

    static void site(ObjectNode o, EagerLint.Site s) {
        o.put("file", s.file()).put("line", s.line()).put("detail", s.detail());
    }
}
