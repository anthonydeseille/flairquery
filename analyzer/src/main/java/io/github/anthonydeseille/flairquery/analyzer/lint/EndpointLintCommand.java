package io.github.anthonydeseille.flairquery.analyzer.lint;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.anthonydeseille.flairquery.analyzer.input.JsonSource;
import io.github.anthonydeseille.flairquery.analyzer.lint.EagerLint.Site;
import io.github.anthonydeseille.flairquery.analyzer.lint.EagerLint.Verdict;
import io.github.anthonydeseille.flairquery.analyzer.lint.EndpointLint.Report;
import io.github.anthonydeseille.flairquery.analyzer.lint.EndpointLint.Use;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * {@code lint --endpoint "GET /books"} (or {@code all}): the EAGER associations of the entities an endpoint loads
 * ({@link EndpointLint}), how the other endpoints use them, and the candidate fix. With {@code --agent URL}, the
 * running application's {@code /fq/profile} adds how often each association is really read, which settles the
 * undetermined ones and picks between the fixes. Writes {@code lint-endpoint.json}. The prover still decides.
 */
final class EndpointLintCommand {

    /** What the agent measured for one association on one endpoint. */
    record Measured(double readRatio, double ownersPerRequest, double targetsPerRequest) { }

    private EndpointLintCommand() { }

    static int run(Path source, Map<String, String> opt, String failOn) throws Exception {
        EndpointLint lint = new EndpointLint(source, jars(opt.get("classpath")));
        List<Report> all = lint.run();
        List<String> names = all.stream().map(Report::endpoint).toList();
        String wanted = opt.get("endpoint");
        List<String> selected = wanted.equals("all") ? names : EndpointLint.matching(names, wanted);
        if (selected.isEmpty()) {
            System.err.println("no endpoint matches \"" + wanted + "\"; endpoints found in " + source + ":");
            names.stream().distinct().sorted().forEach(n -> System.err.println("  " + n));
            return 2;
        }
        JsonNode profile = opt.containsKey("agent") ? JsonSource.http(opt.get("agent")).get("/fq/profile") : null;
        List<Report> reports = all.stream().filter(r -> selected.contains(r.endpoint())).toList();

        Path out = Path.of(opt.getOrDefault("out", "target/lint"));
        Files.createDirectories(out);
        new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT)
                .writeValue(out.resolve("lint-endpoint.json").toFile(), json(reports, all, profile));
        for (Report r : reports) print(r, all, profile);
        if (!lint.unparsed().isEmpty()) {
            System.out.println("not parsed, calls not followed: " + String.join(", ", lint.unparsed()));
        }
        long never = reports.stream().flatMap(r -> r.uses().stream()).filter(u -> u.verdict() == Verdict.NEVER_READ).count();
        System.out.printf("%d endpoint(s), %d EAGER association(s) loaded and never read -> %s%n", reports.size(), never,
                out.resolve("lint-endpoint.json"));
        return failOn.equals("never-read") && never > 0 ? 1 : 0;
    }

    private static void print(Report r, List<Report> all, JsonNode profile) {
        System.out.printf("%s  %s:%d%n", r.endpoint(), r.controller().file(), r.controller().line());
        if (r.loads().isEmpty()) System.out.println("    no entity loaded");
        for (EndpointLint.Load l : r.loads()) {
            System.out.printf("    loads %s  (%s) at %s:%d%n", l.entity(), l.via(), l.site().file(), l.site().line());
        }
        for (Use u : r.uses()) {
            Measured m = measured(profile, r.endpoint(), u);
            System.out.printf("  %-12s %s, EAGER%n", u.verdict(), u.association().association());
            for (EndpointLint.Read x : u.reads()) {
                System.out.printf("    read at %s:%d  %s%s%n", x.site().file(), x.site().line(), x.site().detail(),
                        x.byName() ? "  (matched by name)" : "");
            }
            for (Site s : u.undetermined()) System.out.printf("    %s:%d  %s%n", s.file(), s.line(), s.detail());
            if (m != null) {
                System.out.printf(java.util.Locale.ROOT, "    measured: read on %.0f %% of the %s loaded, %.1f %s per request%n",
                        m.readRatio() * 100, u.association().entity(), m.targetsPerRequest(), u.association().target());
            }
            if (profile != null && m == null) {
                System.out.println("    not measured: the agent has not seen " + u.association().entity() + " on this endpoint, call it first");
            }
            others(r, u, all).forEach((v, e) -> System.out.println("    elsewhere, " + v.name().toLowerCase(java.util.Locale.ROOT)
                    .replace('_', ' ') + ": " + String.join(", ", e)));
            System.out.println("    -> " + candidate(r, u, all, m));
        }
        System.out.println();
    }

    /** The same association on the other endpoints, by verdict. */
    static Map<Verdict, List<String>> others(Report r, Use u, List<Report> all) {
        return all.stream().filter(o -> !o.endpoint().equals(r.endpoint())).flatMap(o -> o.uses().stream()
                        .filter(x -> x.association().association().equals(u.association().association()))
                        .map(x -> Map.entry(x.verdict(), o.endpoint())))
                .distinct().collect(Collectors.groupingBy(Map.Entry::getKey, java.util.TreeMap::new,
                        Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
    }

    /** The fix to try first; LAZY applies to the whole application, so the endpoints reading it are named. */
    static String candidate(Report r, Use u, List<Report> all, Measured m) {
        String lazy = u.association().inverse() ? "LAZY (inverse @OneToOne: needs bytecode enhancement)" : "fetch = FetchType.LAZY";
        String fetch = "JOIN FETCH or @EntityGraph on " + u.load().via();
        Map<Verdict, List<String>> others = others(r, u, all);
        List<String> readers = new ArrayList<>(others.getOrDefault(Verdict.READ, List.of()));
        readers.addAll(others.getOrDefault(Verdict.UNDETERMINED, List.of()));
        String elsewhere = readers.isEmpty() ? "" : "; LAZY applies to the whole application: check the fetch of "
                + String.join(", ", readers);
        if (u.verdict() == Verdict.NEVER_READ) {
            if (m != null && m.readRatio() > 0) {
                return "measured as read although no call was found (reflection, code not followed?): check before "
                        + lazy + elsewhere;
            }
            if (readers.isEmpty() && u.association().verdict() == Verdict.READ) {
                elsewhere = "; also read outside the endpoints, at " + LintDiff.sites(u.association().reads());
            }
            return lazy + elsewhere;
        }
        if (m == null) {
            return (u.verdict() == Verdict.READ ? lazy + " + " + fetch + ", or keep EAGER"
                    : "unknown statically") + ": add --agent URL to measure how often it is read" + elsewhere;
        }
        if (m.readRatio() == 0) return lazy + " (not read under the measured traffic)" + elsewhere;
        if (m.readRatio() < 0.2) return lazy + ", the occasional load is accepted" + elsewhere;
        if (m.readRatio() < 0.8) return lazy + " + @BatchSize, compared with " + fetch + elsewhere;
        return u.load().via().matches(".*\\.(findById|getReferenceById|find)") && others.getOrDefault(Verdict.NEVER_READ, List.of()).isEmpty()
                ? "keep EAGER: loaded by id and almost always read" : lazy + " + " + fetch + elsewhere;
    }

    /** Read ratio and rows from the agent's profile; null when it has not seen the endpoint or the entity. */
    static Measured measured(JsonNode profile, String endpoint, Use u) {
        if (profile == null) return null;
        for (JsonNode e : profile.path("profiles")) {
            if (!e.path("endpoint").asText().equals(endpoint)) continue;
            double targets = 0;
            for (JsonNode x : e.path("entities")) {
                if (simple(x.path("entity").asText()).equals(u.association().target())) targets = x.path("perRequest").asDouble();
            }
            for (JsonNode x : e.path("entities")) {
                for (JsonNode a : x.path("attributes")) {
                    // the entity may be a subclass of the one declaring the association
                    if (a.path("name").asText().equals(u.association().field())
                            && (simple(x.path("entity").asText()).equals(u.association().entity())
                            || simple(x.path("entity").asText()).equals(u.load().entity()))) {
                        return new Measured(a.path("readRatio").asDouble(), x.path("perRequest").asDouble(), targets);
                    }
                }
            }
        }
        return null;
    }

    private static String simple(String type) {
        return type.substring(Math.max(type.lastIndexOf('.'), type.lastIndexOf('$')) + 1);
    }

    /** A classpath, or a file holding one (as written by {@code mvn dependency:build-classpath}). */
    static List<Path> jars(String classpath) throws Exception {
        if (classpath == null || classpath.isBlank()) return List.of();
        String cp = classpath;
        if (!cp.endsWith(".jar") && !cp.contains(File.pathSeparator)) cp = Files.readString(Path.of(cp)).strip();
        return Arrays.stream(cp.split(File.pathSeparator)).filter(s -> !s.isBlank()).map(Path::of).toList();
    }

    static ArrayNode json(List<Report> reports, List<Report> all, JsonNode profile) {
        ArrayNode root = new ObjectMapper().createArrayNode();
        for (Report r : reports) {
            ObjectNode o = root.addObject().put("endpoint", r.endpoint());
            LintCommand.site(o.putObject("controller"), r.controller());
            ArrayNode loads = o.putArray("loads");
            r.loads().forEach(l -> LintCommand.site(loads.addObject().put("entity", l.entity()).put("via", l.via()), l.site()));
            ArrayNode uses = o.putArray("associations");
            for (Use u : r.uses()) {
                Measured m = measured(profile, r.endpoint(), u);
                ObjectNode x = uses.addObject().put("association", u.association().association())
                        .put("verdict", u.verdict().name());
                ArrayNode reads = x.putArray("reads");
                u.reads().forEach(s -> LintCommand.site(reads.addObject().put("byName", s.byName()), s.site()));
                ArrayNode und = x.putArray("undetermined");
                u.undetermined().forEach(s -> LintCommand.site(und.addObject(), s));
                if (m != null) {
                    x.putObject("measured").put("readRatio", m.readRatio()).put("ownersPerRequest", m.ownersPerRequest())
                            .put("targetsPerRequest", m.targetsPerRequest());
                }
                ObjectNode others = x.putObject("otherEndpoints");
                others(r, u, all).forEach((v, e) -> e.forEach(others.withArray(v.name())::add));
                x.put("candidateFix", candidate(r, u, all, m));
            }
        }
        return root;
    }
}
