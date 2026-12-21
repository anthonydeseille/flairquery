package io.github.anthonydeseille.flairquery.analyzer.size;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The phase 6 scorecard of the infrastructure merge requests, from replay reports written by hand. */
class InfraMrScorecardTest {

    static final ObjectMapper JSON = new ObjectMapper();
    static final String DEMO = "Deployment/demo-app/demo-app";
    static final String PG = "postgres:Deployment/postgres";

    static String id(Sizer.Rule rule, String target) {
        return Sizer.id(rule, target);
    }

    /** A replay: baseline and control findings, proofs (rule, target, change, status), the accepted stack. */
    static final class Report {
        final ObjectNode r = JSON.createObjectNode();
        final ArrayNode baseline = r.putObject("baseline").putArray("findings");
        final ArrayNode control = r.putObject("control").putArray("findings");
        final ArrayNode proofs = r.putArray("proofs");
        final ObjectNode accepted = r.putObject("accepted");
        final ArrayNode patches = accepted.putArray("patches");
        final ArrayNode files = accepted.putArray("files");
        final ArrayNode left = accepted.putArray("findingsLeft");

        Report reported(Sizer.Rule rule, String target, boolean twice) {
            baseline.add(id(rule, target));
            if (twice) control.add(id(rule, target));
            return this;
        }

        Report proof(Sizer.Rule rule, String target, String change, String status, String... reasons) {
            ObjectNode p = proofs.addObject().put("finding", id(rule, target)).put("rule", rule.name()).put("target", target)
                    .put("change", change).put("status", status);
            ArrayNode why = p.putArray("reasons");
            for (String x : reasons) why.add(x);
            if (status.equals("ACCEPTED")) {
                if (!patches.toString().contains(id(rule, target))) patches.add(id(rule, target));
                files.addObject().put("finding", id(rule, target)).put("rule", rule.name()).put("name", "demo-app")
                        .put("summary", change);
            }
            return this;
        }

        Report left(Sizer.Rule rule, String target) {
            left.add(rule.name() + " " + target);
            return this;
        }
    }

    static JsonNode mr(String overlay, String decision) {
        ObjectNode e = JSON.createObjectNode().put("fix", "infra-" + overlay).put("decision", decision).put("why", "because");
        if (decision.equals("SELECTED")) e.put("branch", "flairquery/infra-" + overlay);
        return e;
    }

    static Report dev() {
        return new Report()
                .reported(Sizer.Rule.CPU_THROTTLED, DEMO, true)
                .reported(Sizer.Rule.JVM_HEAP_TOO_LARGE, DEMO, true)
                .reported(Sizer.Rule.REQUESTS_BELOW_USAGE, DEMO, true)
                .reported(Sizer.Rule.WORK_MEM_SPILLS, PG, true)
                .reported(Sizer.Rule.REQUESTS_BELOW_USAGE, "Deployment/postgres/postgres", true)
                .proof(Sizer.Rule.CPU_THROTTLED, DEMO, "limits cpu 500m -> 1", "ACCEPTED")
                .proof(Sizer.Rule.CPU_THROTTLED, DEMO, "limits cpu 1 -> 2", "ACCEPTED")
                .proof(Sizer.Rule.JVM_HEAP_TOO_LARGE, DEMO, "MaxRAMPercentage=55", "ACCEPTED")
                .proof(Sizer.Rule.WORK_MEM_SPILLS, PG, "work_mem=32MB", "ACCEPTED")
                .proof(Sizer.Rule.REQUESTS_BELOW_USAGE, DEMO, "requests 650m/512Mi", "ACCEPTED")
                .proof(Sizer.Rule.REQUESTS_BELOW_USAGE, "Deployment/postgres/postgres", "requests cpu 100m -> 475m", "REJECTED",
                        "new finding: REQUESTS_BELOW_USAGE on " + DEMO)
                .left(Sizer.Rule.REQUESTS_BELOW_USAGE, "Deployment/postgres/postgres");
    }

    static Report poolOverflow() {
        return new Report()
                .reported(Sizer.Rule.POOL_EXCEEDS_CONNECTIONS, PG, true)
                .reported(Sizer.Rule.SHARED_BUFFERS_SMALL, PG, false)      // a cold cache in the first run only
                .reported(Sizer.Rule.CPU_THROTTLED, DEMO, true)
                .proof(Sizer.Rule.POOL_EXCEEDS_CONNECTIONS, PG, "HIKARI_MAX_POOL 20 -> 10", "ACCEPTED")
                .left(Sizer.Rule.CPU_THROTTLED, DEMO);
    }

    static Map<String, InfraMrScorecard.Row> rows(InfraMrScorecard.Card card) {
        Map<String, InfraMrScorecard.Row> m = new java.util.LinkedHashMap<>();
        card.rows().forEach(r -> m.put(r.trap(), r));
        return m;
    }

    @Test
    void everyTrapReportedIsProposedByTheMergeRequestOfItsOverlay() {
        InfraMrScorecard.Card card = InfraMrScorecard.of(List.of(
                new InfraMrScorecard.Overlay("dev", dev().r, mr("dev", "SELECTED")),
                new InfraMrScorecard.Overlay("pool-overflow", poolOverflow().r, mr("pool-overflow", "SELECTED"))));
        Map<String, InfraMrScorecard.Row> rows = rows(card);

        assertThat(rows.get("I3").status()).isEqualTo(InfraMrScorecard.Status.PROPOSED);
        assertThat(rows.get("I3").merge()).isEqualTo("flairquery/infra-dev");
        assertThat(rows.get("I3").detail()).isEqualTo("limits cpu 500m -> 1, then limits cpu 1 -> 2 (dev)");
        assertThat(rows.get("I6").merge()).isEqualTo("flairquery/infra-pool-overflow");
        // reported by one baseline run of two: intermittent, not a trap triggered, never "resolved" by the pool patch
        assertThat(rows.get("I5").status()).isEqualTo(InfraMrScorecard.Status.NOT_TRIGGERED);
        assertThat(rows.get("I5").detail()).contains("one of the two baseline runs only on pool-overflow");
        assertThat(rows.get("witness").status()).isEqualTo(InfraMrScorecard.Status.CLEAN);

        // the findings outside the traps, with their verdict
        assertThat(card.others()).extracting(InfraMrScorecard.Other::status).containsExactly("REJECTED");
        assertThat(card.others().get(0).detail()).startsWith("new finding");
        assertThat(InfraMrScorecard.summary(card))
                .isEqualTo("phase 6: 5/5 infrastructure traps proposed in 2 merge request(s), witness clean");
        assertThat(InfraMrScorecard.markdown(card)).contains("| I5 | shared_buffers 32MB | NOT_TRIGGERED | - |");
    }

    @Test
    void deferredRejectedAndGoneWithTheOtherPatches() {
        Report dev = dev();
        // I1 rejected, but gone once the other patches are applied (not in findingsLeft): proposed, no patch of its own
        dev.files.removeAll();
        dev.proofs.removeAll();
        dev.proof(Sizer.Rule.CPU_THROTTLED, DEMO, "limits cpu 500m -> 1", "ACCEPTED")
           .proof(Sizer.Rule.JVM_HEAP_TOO_LARGE, DEMO, "MaxRAMPercentage=55", "REJECTED", "slower: /authors")
           .proof(Sizer.Rule.WORK_MEM_SPILLS, PG, "work_mem=32MB", "REJECTED", "slower: /reviews/ranking")
           .left(Sizer.Rule.WORK_MEM_SPILLS, PG);
        Map<String, InfraMrScorecard.Row> rows = rows(InfraMrScorecard.of(List.of(
                new InfraMrScorecard.Overlay("dev", dev.r, mr("dev", "SELECTED")))));
        assertThat(rows.get("I1").status()).isEqualTo(InfraMrScorecard.Status.PROPOSED);
        assertThat(rows.get("I1").detail()).startsWith("no patch of its own");
        assertThat(rows.get("I4").status()).isEqualTo(InfraMrScorecard.Status.NOT_PROPOSED);
        assertThat(rows.get("I4").detail()).isEqualTo("dev: REJECTED, slower: /reviews/ranking");
        assertThat(rows.get("I6").status()).isEqualTo(InfraMrScorecard.Status.NOT_DEPLOYED);

        // the same proofs, measured before the code fixes: deferred, never proposed
        Map<String, InfraMrScorecard.Row> deferred = rows(InfraMrScorecard.of(List.of(
                new InfraMrScorecard.Overlay("dev", dev().r, mr("dev", "DEFERRED")))));
        assertThat(deferred.get("I3").status()).isEqualTo(InfraMrScorecard.Status.DEFERRED);
        assertThat(deferred.get("I3").detail()).endsWith(": because");
    }

    @Test
    void aPatchedOrReportedWitnessIsFlagged() {
        Report dev = dev();
        dev.files.addObject().put("finding", "requests-below-usage-deployment-fq-collector-collector").put("name", "fq-collector")
                .put("summary", "fq-collector: requests memory 224Mi -> 300Mi");
        assertThat(rows(InfraMrScorecard.of(List.of(new InfraMrScorecard.Overlay("dev", dev.r, mr("dev", "SELECTED")))))
                .get("witness").status()).isEqualTo(InfraMrScorecard.Status.FLAGGED);
    }

    @Test
    void readsEachOverlayWithItsReplayAndSkipsDirectoriesPutAside(@TempDir Path tmp) throws Exception {
        Path mrs = tmp.resolve("mr-infra");
        Path proofs = tmp.resolve("infra-proofs");
        for (String d : List.of("dev", "dev-old")) {
            Files.createDirectories(mrs.resolve(d));
            Files.writeString(mrs.resolve(d).resolve("index.json"), JSON.createArrayNode().add(mr("dev", "SELECTED")).toString());
            Files.createDirectories(proofs.resolve(d).resolve("measurements"));
            ObjectNode r = dev().r;
            r.set("control", JSON.createObjectNode());           // a replay written before the control's findings
            Files.writeString(proofs.resolve(d).resolve("report.json"), r.toString());
            Files.writeString(proofs.resolve(d).resolve("measurements/baseline-control.json"),
                    "{\"findings\":[{\"id\":\"" + id(Sizer.Rule.CPU_THROTTLED, DEMO) + "\"}]}");
        }
        List<InfraMrScorecard.Overlay> overlays = InfraMrScorecard.read(mrs, proofs);
        assertThat(overlays).extracting(InfraMrScorecard.Overlay::name).containsExactly("dev");
        assertThat(overlays.get(0).report().path("control").path("findings").size()).isEqualTo(1);

        assertThat(InfraMrScorecard.run(Map.of("mrs", mrs.toString(), "proofs", proofs.toString()))).isZero();
        assertThat(Files.readString(mrs.resolve("scorecard.md"))).contains("| I3 | CPU limit 500m");
        assertThat(InfraMrScorecard.run(Map.of("mrs", tmp.resolve("none").toString()))).isEqualTo(2);
    }

    /**
     * The replays of 2026-12-20 on kind (profile S, the demo with its code fixes), frozen in
     * {@code src/test/resources/size/replays}: the phase 6 scorecard of the merge requests.
     */
    @Test
    void phase6ScorecardOfTheFrozenReplays() throws Exception {
        Path replays = Path.of(getClass().getResource("/size/replays").toURI());
        InfraMrScorecard.Card card = InfraMrScorecard.of(InfraMrScorecard.read(replays.resolve("mr-infra"), replays.resolve("infra-proofs")));
        Map<String, InfraMrScorecard.Row> rows = rows(card);
        for (String trap : List.of("I1", "I2", "I3", "I4")) {
            assertThat(rows.get(trap).merge()).as(trap).isEqualTo("flairquery/infra-dev");
        }
        assertThat(rows.get("I6").merge()).isEqualTo("flairquery/infra-pool-overflow");
        assertThat(rows.get("I5").status()).isEqualTo(InfraMrScorecard.Status.NOT_TRIGGERED);
        assertThat(card.others()).extracting(InfraMrScorecard.Other::finding, InfraMrScorecard.Other::status).containsExactly(
                org.assertj.core.groups.Tuple.tuple("CPU_THROTTLED Deployment/postgres/postgres", "ACCEPTED"),
                org.assertj.core.groups.Tuple.tuple("REQUESTS_BELOW_USAGE Deployment/postgres/postgres", "REJECTED"));
        assertThat(InfraMrScorecard.summary(card))
                .isEqualTo("phase 6: 5/5 infrastructure traps proposed in 2 merge request(s), witness clean");
    }
}
