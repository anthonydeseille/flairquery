package io.github.anthonydeseille.flairquery.analyzer.size;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Phase 6 scorecard of the demo's infrastructure traps (ground truth: {@code demo-app/TRAPS.md}, I1-I6), at the end of
 * the chain: for each trap, whether it is proposed as a merge request ({@code mr-infra}), by which one and with which
 * proven change. A trap is PROPOSED when a patch of its finding was accepted by {@code prove-infra} and is part of a
 * SELECTED merge request, or when the finding was reported and is gone once the other patches of that merge request
 * are applied; DEFERRED when its merge request is; NOT_PROPOSED when it was reported but no merge request holds a
 * proven change for it. I5 only hurts when the data outgrow shared_buffers: NOT_TRIGGERED when no replay reported it;
 * I6 only exists with the {@code pool-overflow} overlay: NOT_DEPLOYED when no replay reported it. A finding reported
 * by only one of the replay's two baseline runs (its control) is intermittent, not a trap triggered. The witness (the
 * collector, the replay's observer) stays CLEAN when no merge request patches it and no replay reported it.
 *
 * <p>The findings that are not numbered traps (true ones, such as PostgreSQL's CPU) are listed after the traps.
 */
public final class InfraMrScorecard {

    public enum Status { PROPOSED, DEFERRED, NOT_PROPOSED, NOT_DETECTED, NOT_TRIGGERED, NOT_DEPLOYED, CLEAN, FLAGGED }

    /** One overlay: its replay ({@code report.json}) and its merge request decision ({@code index.json}'s entry). */
    public record Overlay(String name, JsonNode report, JsonNode mr) {
        boolean selected() {
            return "SELECTED".equals(mr.path("decision").asText());
        }

        boolean deferred() {
            return "DEFERRED".equals(mr.path("decision").asText());
        }

        String branch() {
            return mr.path("branch").asText("flairquery/" + mr.path("fix").asText());
        }
    }

    /**
     * @param merge  the merge request holding the trap's change, null when none
     * @param detail the proven change(s), or why it is not proposed
     */
    public record Row(String trap, String title, Status status, String merge, String detail) { }

    /** A finding outside the numbered traps, with its verdict. */
    public record Other(String overlay, String finding, String status, String change, String detail) { }

    public record Card(List<Row> rows, List<Other> others) { }

    private static final ObjectMapper JSON = new ObjectMapper();

    private InfraMrScorecard() { }

    /**
     * Reads every overlay of {@code mrs} ({@code <mrs>/<overlay>/index.json}, whose merge request is
     * {@code infra-<overlay>}) with its replay {@code <proofs>/<overlay>/report.json}. Directories put aside under
     * another name (an older run) are skipped: their merge request does not carry their name.
     */
    public static List<Overlay> read(Path mrs, Path proofs) throws IOException {
        List<Overlay> overlays = new ArrayList<>();
        if (!Files.isDirectory(mrs)) return overlays;
        try (Stream<Path> dirs = Files.list(mrs)) {
            for (Path d : dirs.sorted().toList()) {
                String name = d.getFileName().toString();
                Path index = d.resolve("index.json");
                Path report = proofs.resolve(name).resolve("report.json");
                if (!Files.isRegularFile(index) || !Files.isRegularFile(report)) continue;
                JsonNode entry = JSON.readTree(index.toFile()).path(0);
                if (!("infra-" + name).equals(entry.path("fix").asText())) continue;
                ObjectNode r = (ObjectNode) JSON.readTree(report.toFile());
                Path control = proofs.resolve(name).resolve("measurements").resolve("baseline-control.json");
                if (!r.path("control").has("findings") && r.path("control").isObject() && Files.isRegularFile(control)) {
                    // replays written before the control's findings were part of the report
                    List<String> ids = new ArrayList<>();
                    JSON.readTree(control.toFile()).path("findings").forEach(f -> ids.add(f.path("id").asText()));
                    ((ObjectNode) r.get("control")).set("findings", JSON.valueToTree(ids));
                }
                overlays.add(new Overlay(name, r, entry));
            }
        }
        return overlays;
    }

    public static Card of(List<Overlay> overlays) {
        List<Row> rows = new ArrayList<>();
        Set<JsonNode> covered = new LinkedHashSet<>();
        for (InfraScorecard.Trap t : InfraScorecard.TRAPS) {
            rows.add(row(t, overlays, covered));
        }
        rows.add(witness(overlays));
        List<Other> others = new ArrayList<>();
        for (Overlay o : overlays) {
            for (JsonNode p : o.report().path("proofs")) {
                if (covered.contains(p) || observer(p.path("target").asText())) continue;
                boolean inMr = p.path("status").asText().equals("ACCEPTED") && accepted(o, p);
                others.add(new Other(o.name(), p.path("rule").asText() + " " + p.path("target").asText(),
                        p.path("status").asText(), p.path("change").asText(),
                        inMr ? (o.selected() ? "in " + o.branch() : o.mr().path("decision").asText() + ": " + o.mr().path("why").asText())
                             : firstReason(p)));
            }
        }
        return new Card(rows, others);
    }

    private static Row row(InfraScorecard.Trap t, List<Overlay> overlays, Set<JsonNode> covered) {
        String prefix = Sizer.id(t.rule(), t.target());
        Row deferred = null;
        Row viaOthers = null;
        List<String> why = new ArrayList<>();
        List<String> once = new ArrayList<>();
        boolean reported = false;
        for (Overlay o : overlays) {
            List<JsonNode> own = new ArrayList<>();
            for (JsonNode p : o.report().path("proofs")) {
                if (p.path("rule").asText().equals(t.rule().name()) && p.path("target").asText().startsWith(t.target())) {
                    own.add(p);
                    covered.add(p);
                }
            }
            boolean inBaseline = texts(o.report().path("baseline").path("findings")).stream().anyMatch(id -> id.startsWith(prefix));
            JsonNode control = o.report().path("control").path("findings");
            if (inBaseline && control.isArray() && texts(control).stream().noneMatch(id -> id.startsWith(prefix))) {
                inBaseline = false;                     // one baseline run of two: intermittent
                if (own.isEmpty()) once.add(o.name());
            }
            reported |= inBaseline || !own.isEmpty();
            List<String> changes = own.stream()
                    .filter(p -> p.path("status").asText().equals("ACCEPTED") && accepted(o, p))
                    .map(p -> p.path("change").asText()).toList();
            if (!changes.isEmpty()) {
                String detail = String.join(", then ", changes) + " (" + o.name() + ")";
                if (o.selected()) return new Row(t.id(), t.title(), Status.PROPOSED, o.branch(), detail);
                if (o.deferred() && deferred == null) {
                    deferred = new Row(t.id(), t.title(), Status.DEFERRED, o.branch(),
                            detail + ": " + o.mr().path("why").asText());
                }
                continue;
            }
            own.forEach(p -> why.add(o.name() + ": " + p.path("status").asText() + ", " + firstReason(p)));
            if (inBaseline && o.selected() && viaOthers == null && texts(o.report().path("accepted").path("findingsLeft"))
                    .stream().noneMatch(f -> f.startsWith(t.rule().name() + " " + t.target()))) {
                viaOthers = new Row(t.id(), t.title(), Status.PROPOSED, o.branch(),
                        "no patch of its own: gone once the other patches are applied (" + o.name() + ")");
            }
        }
        if (viaOthers != null) return viaOthers;
        if (deferred != null) return deferred;
        if (reported) {
            return new Row(t.id(), t.title(), Status.NOT_PROPOSED, null,
                    why.isEmpty() ? "reported, never replayed" : String.join("; ", why));
        }
        String intermittent = once.isEmpty() ? "" : "; reported by one of the two baseline runs only on " + String.join(", ", once)
                + " (intermittent)";
        if (t.id().equals("I5")) {
            return new Row(t.id(), t.title(), Status.NOT_TRIGGERED, null,
                    "not reported by the replays (on profile S the data fit in shared_buffers; visible on profile M)" + intermittent);
        }
        if (t.id().equals("I6")) {
            return new Row(t.id(), t.title(), Status.NOT_DEPLOYED, null, "no replay of the pool-overflow overlay" + intermittent);
        }
        return new Row(t.id(), t.title(), Status.NOT_DETECTED, null, "not reported by any replay" + intermittent);
    }

    private static Row witness(List<Overlay> overlays) {
        for (Overlay o : overlays) {
            for (JsonNode f : o.report().path("accepted").path("files")) {
                if (observer(f.path("name").asText())) {
                    return new Row("witness", "Collector (" + InfraScorecard.WITNESS + ")", Status.FLAGGED, o.branch(),
                            "patched: " + f.path("summary").asText());
                }
            }
            for (String id : texts(o.report().path("baseline").path("findings"))) {
                if (id.contains("fq-collector")) {
                    return new Row("witness", "Collector (" + InfraScorecard.WITNESS + ")", Status.FLAGGED, null,
                            "reported by the " + o.name() + " replay: " + id);
                }
            }
        }
        return new Row("witness", "Collector (" + InfraScorecard.WITNESS + ")", Status.CLEAN, null,
                "never patched, never reported");
    }

    /** Whether the proof's patches are in the overlay's accepted stack (every step of a finding proven in steps). */
    private static boolean accepted(Overlay o, JsonNode proof) {
        for (JsonNode f : o.report().path("accepted").path("files")) {
            if (f.path("finding").asText().equals(proof.path("finding").asText())) return true;
        }
        return false;
    }

    private static boolean observer(String target) {
        return InfraProver.OBSERVERS.stream().anyMatch(target::contains);
    }

    private static String firstReason(JsonNode proof) {
        JsonNode reasons = proof.path("reasons");
        return reasons.isEmpty() ? proof.path("status").asText().toLowerCase(java.util.Locale.ROOT) : reasons.get(0).asText();
    }

    private static List<String> texts(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asText()));
        return out;
    }

    public static String markdown(Card card) {
        StringBuilder sb = new StringBuilder("# Infrastructure trap scorecard (phase 6, `mr-infra`)\n\n")
                .append("| Trap | Title | Status | Merge request | Detail |\n|---|---|---|---|---|\n");
        for (Row r : card.rows()) {
            sb.append("| ").append(r.trap()).append(" | ").append(r.title()).append(" | ").append(r.status())
              .append(" | ").append(r.merge() == null ? "-" : "`" + r.merge() + "`")
              .append(" | ").append(r.detail().replace("|", "\\|")).append(" |\n");
        }
        if (!card.others().isEmpty()) {
            sb.append("\nOther findings (not numbered traps):\n\n| Overlay | Finding | Verdict | Change | Detail |\n|---|---|---|---|---|\n");
            for (Other o : card.others()) {
                sb.append("| ").append(o.overlay()).append(" | ").append(o.finding()).append(" | ").append(o.status())
                  .append(" | ").append(o.change().replace("|", "\\|")).append(" | ").append(o.detail().replace("|", "\\|")).append(" |\n");
            }
        }
        sb.append('\n').append(summary(card)).append('\n');
        return sb.toString();
    }

    public static String summary(Card card) {
        List<Row> traps = card.rows().stream().filter(r -> r.trap().startsWith("I")).toList();
        long proposed = traps.stream().filter(r -> r.status() == Status.PROPOSED).count();
        long inScope = traps.stream().filter(r -> r.status() != Status.NOT_TRIGGERED && r.status() != Status.NOT_DEPLOYED).count();
        long merges = traps.stream().filter(r -> r.status() == Status.PROPOSED).map(Row::merge).distinct().count();
        boolean clean = card.rows().stream().anyMatch(r -> r.status() == Status.CLEAN);
        return "phase 6: " + proposed + "/" + inScope + " infrastructure traps proposed in " + merges + " merge request(s)"
                + (clean ? ", witness clean" : ", WITNESS FLAGGED");
    }

    /** {@code infra-scorecard --mrs target/mr-infra --proofs target/infra-proofs [--out target/mr-infra/scorecard.md]} */
    public static int run(Map<String, String> opt) throws IOException {
        Path mrs = Path.of(opt.getOrDefault("mrs", "target/mr-infra"));
        List<Overlay> overlays = read(mrs, Path.of(opt.getOrDefault("proofs", "target/infra-proofs")));
        if (overlays.isEmpty()) {
            System.err.println("no merge request in " + mrs + ": run mr-infra first");
            return 2;
        }
        Card card = of(overlays);
        String md = markdown(card);
        Path out = Path.of(opt.getOrDefault("out", mrs.resolve("scorecard.md").toString()));
        Files.writeString(out, md);
        for (Row r : card.rows()) {
            System.out.printf("%-8s %-13s %s%n", r.trap(), r.status(), r.merge() == null ? r.detail() : r.merge() + ": " + r.detail());
        }
        System.out.println(summary(card) + " -> " + out);
        return 0;
    }

    public static final String USAGE = "usage: infra-scorecard [--mrs target/mr-infra] [--proofs target/infra-proofs] [--out FILE]";
}
