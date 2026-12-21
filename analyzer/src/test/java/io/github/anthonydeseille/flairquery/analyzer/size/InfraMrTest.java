package io.github.anthonydeseille.flairquery.analyzer.size;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.anthonydeseille.flairquery.analyzer.forge.PublishCommand;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@code mr-infra} without a cluster nor kubectl: the renderer is faked (it concatenates the overlay's files). */
class InfraMrTest {

    static final ObjectMapper JSON = new ObjectMapper();
    static final Path OVERLAY = Path.of("deploy/k8s/overlays/dev");
    static final String KUSTOMIZATION = "kind: Kustomization\nresources:\n  - ../../base\npatches:\n  - path: own.yaml\n";

    @TempDir
    Path tmp;
    Path repo;
    Path proofs;
    Path out;

    @BeforeEach
    void setUp() throws Exception {
        repo = tmp.resolve("repo");
        proofs = tmp.resolve("proofs");
        out = tmp.resolve("out");
        Files.createDirectories(repo.resolve(OVERLAY));
        Files.writeString(repo.resolve(OVERLAY).resolve("kustomization.yaml"), KUSTOMIZATION);
        Files.createDirectories(proofs.resolve("overlays/accepted"));
        Files.writeString(proofs.resolve("overlays/accepted/cpu.yaml"), "cpu: 1\n");
        Files.writeString(proofs.resolve("overlays/accepted/pool.yaml"), "pool: 10\n");
        Files.writeString(proofs.resolve("accepted-rendered.yaml"), "pool: 10\n---\ncpu: 1\n");
        report(List.of("lazy-book-publisher"));
    }

    void report(List<String> codeFixes) throws Exception {
        ObjectNode r = JSON.createObjectNode().put("profile", "S").put("rounds", 60);
        r.set("codeFixes", JSON.valueToTree(codeFixes));
        var proofsNode = r.putArray("proofs");
        proof(proofsNode.addObject(), "cpu", "CPU_THROTTLED", "Deployment/demo-app/demo-app", "demo-app/demo-app: limits cpu 500m -> 1", 0.4, 0.2);
        proof(proofsNode.addObject(), "pool", "POOL_EXCEEDS_CONNECTIONS", "postgres:Deployment/postgres", "demo-app: HIKARI_MAX_POOL 20 -> 10", 0.2, 0.1);
        proofsNode.addObject().put("finding", "sb").put("rule", "SHARED_BUFFERS_SMALL").put("target", "postgres:Deployment/postgres")
                .put("status", "INCONCLUSIVE").putArray("reasons").add("no longer reported");
        ObjectNode acc = r.putObject("accepted").put("rendered", "accepted-rendered.yaml");
        acc.putArray("patches").add("cpu").add("pool");
        acc.set("files", JSON.valueToTree(List.of(
                Map.of("finding", "cpu", "rule", "CPU_THROTTLED", "kind", "Deployment", "name", "demo-app", "file", "overlays/accepted/cpu.yaml"),
                Map.of("finding", "pool", "rule", "POOL_EXCEEDS_CONNECTIONS", "kind", "Deployment", "name", "demo-app", "file", "overlays/accepted/pool.yaml"))));
        r.putObject("control").putObject("p95RelativeDifference").put("/authors?limit=20", 0.55);
        JSON.writeValue(proofs.resolve("report.json").toFile(), r);
    }

    static void proof(ObjectNode p, String id, String rule, String target, String change, double before, double after) {
        p.put("finding", id).put("rule", rule).put("target", target).put("title", id + " title").put("change", change).put("status", "ACCEPTED");
        ObjectNode rep = p.putObject("report");
        rep.putArray("checks").addObject().put("check", "finding gone").put("passed", true).put("detail", "a | b");
        rep.putArray("latency").addObject().put("path", "/authors?limit=20").put("p95Before", before).put("p95After", after);
    }

    static String render(Path overlay) throws Exception {
        assertThat(Files.readString(overlay.resolve("kustomization.yaml"))).endsWith("components:\n  - flairquery-sizing\n");
        assertThat(Files.readString(overlay.resolve("flairquery-sizing/kustomization.yaml"))).contains("kind: \"Component\"")
                .containsSubsequence("path: \"cpu.yaml\"", "path: \"pool.yaml\"");
        return Files.readString(overlay.resolve("flairquery-sizing/cpu.yaml")) + "---\n"
                + Files.readString(overlay.resolve("flairquery-sizing/pool.yaml"));
    }

    @Test
    void oneMergeRequestHoldsTheWholeProvenStack() throws Exception {
        ObjectNode e = InfraMrCommand.plan(proofs, repo, OVERLAY, out, List.of("lazy-book-publisher"), InfraMrTest::render);
        assertThat(e.path("decision").asText()).as(e.toString()).isEqualTo("SELECTED");

        // read back by publish, unchanged; its paths start at the repository's root (git apply -p1), not at demo-app/
        assertThat(PublishCommand.patchRoot(out)).contains(".");
        var requests = PublishCommand.requests(out);
        assertThat(requests).singleElement().satisfies(r -> {
            assertThat(r.branch()).isEqualTo("flairquery/infra-dev");
            assertThat(r.title()).isEqualTo("FlairQuery: right-size demo-app in dev (CPU limit, connection pool)");
            assertThat(Files.readString(r.patch())).contains("+++ b/deploy/k8s/overlays/dev/flairquery-sizing/cpu.yaml",
                    "+components:", "+  - flairquery-sizing");
            assertThat(r.body()).contains("**Merge it after the code fixes** `flairquery/lazy-book-publisher`")
                    .contains("a \\| b")
                    .contains("| `/authors?limit=20` | 400 → 100 ms | 55 % |")       // first before, last after
                    .contains("scale the workload down first")
                    .contains("SHARED_BUFFERS_SMALL `postgres:Deployment/postgres`: INCONCLUSIVE, no longer reported")
                    .doesNotContain("Restarts PostgreSQL");                          // only the pool of demo-app changes
        });
        // the repository itself is untouched, nothing left behind
        assertThat(Files.readString(repo.resolve(OVERLAY).resolve("kustomization.yaml"))).isEqualTo(KUSTOMIZATION);
        assertThat(repo.resolve(OVERLAY).resolve("flairquery-sizing")).doesNotExist();
        assertThat(out.resolve("work")).doesNotExist();
    }

    @Test
    void deferredWhileProvenCodeFixesWereNotMeasured() throws Exception {
        InfraMrCommand.plan(proofs, repo, OVERLAY, out, List.of(), InfraMrTest::render);
        ObjectNode e = InfraMrCommand.plan(proofs, repo, OVERLAY, out, List.of("lazy-book-publisher", "index"), InfraMrTest::render);
        assertThat(e.path("decision").asText()).isEqualTo("DEFERRED");
        assertThat(e.path("why").asText()).contains("[index]");
        assertThat(PublishCommand.requests(out)).isEmpty();
        assertThat(out.resolve("infra-dev")).doesNotExist();      // the previous run's is removed
    }

    @Test
    void refusedWhenTheOverlayRendersSomethingElseThanWhatWasProven() throws Exception {
        ObjectNode e = InfraMrCommand.plan(proofs, repo, OVERLAY, out, List.of(), dir -> "cpu: 1\n---\npool: 14\n");
        assertThat(e.path("decision").asText()).isEqualTo("NOT_PROVEN");
        assertThat(PublishCommand.requests(out)).isEmpty();
    }

    @Test
    void componentIsAppendedToTheOverlayAsWritten() throws Exception {
        assertThat(InfraMrCommand.addComponent("resources:\n  - a\n", "x")).isEqualTo("resources:\n  - a\ncomponents:\n  - x\n");
        assertThat(InfraMrCommand.addComponent("components: # ours\n- a\n# kept\npatches:\n  - path: p\n", "x"))
                .isEqualTo("components: # ours\n- a\n- x\n# kept\npatches:\n  - path: p\n");
        assertThatThrownBy(() -> InfraMrCommand.addComponent("components: [a]\n", "x")).isInstanceOf(InfraPatches.Unsupported.class);
    }

    @Test
    void replayRunsOnTheImageBuiltWithTheCodeFixes() throws Exception {
        List<ObjectNode> items = Relocation.relocate(InfraProveTest.rendered(), "fq-prove", 10);
        assertThat(Relocation.replaceImages(items, Map.of("flairquery/demo-app:dev", "flairquery/demo-app:fixed", "absent:1", "x")))
                .containsExactly("flairquery/demo-app:dev");
        JsonNode pod = Relocation.deployments(items).get("demo-app").path("spec").path("template").path("spec");
        assertThat(pod.path("containers").get(0).path("image").asText()).isEqualTo("flairquery/demo-app:fixed");
        assertThat(pod.path("initContainers").get(0).path("image").asText()).isEqualTo("flairquery/agent:dev");
    }
}
