package io.github.anthonydeseille.flairquery.analyzer.lint;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static io.github.anthonydeseille.flairquery.analyzer.lint.LintDiff.Kind.NEW;
import static io.github.anthonydeseille.flairquery.analyzer.lint.LintDiff.Kind.NOW_READ;
import static io.github.anthonydeseille.flairquery.analyzer.lint.LintDiff.Kind.NOW_UNDETERMINED;
import static io.github.anthonydeseille.flairquery.analyzer.lint.LintDiff.Kind.NO_LONGER_EAGER;
import static io.github.anthonydeseille.flairquery.analyzer.lint.LintDiff.Kind.NO_LONGER_READ;
import static org.assertj.core.api.Assertions.assertThat;

/** Base and head of a pull request as two source trees; only what the change does is reported. */
class LintDiffTest {

    @TempDir
    Path dir;

    static final String BOOK = """
            package com.x.domain;
            import jakarta.persistence.*;
            @Entity
            public class Book {
                @Id Long id;
                @ManyToOne
                private Publisher publisher;
                @ManyToOne
                private Shelf shelf;
                public Publisher getPublisher() { return publisher; }
                public Shelf getShelf() { return shelf; }
            }
            """;
    static final String SERVICE = """
            package com.x.service;
            class BookService {
                String name(com.x.domain.Book b) { return b.getPublisher().getName(); }
            }
            """;

    Path tree(String name, Map<String, String> files) throws Exception {
        Path root = dir.resolve(name);
        for (var e : files.entrySet()) {
            Path p = root.resolve("src/main/java/com/x/" + e.getKey());
            Files.createDirectories(p.getParent());
            Files.writeString(p, e.getValue());
        }
        return root;
    }

    List<LintDiff.Change> diff(Map<String, String> base, Map<String, String> head) throws Exception {
        return LintDiff.compare(new EagerLint(tree("base", base)).run(), new EagerLint(tree("head", head)).run());
    }

    @Test
    void unchangedDebtIsNotReported() throws Exception {
        assertThat(diff(Map.of("domain/Book.java", BOOK), Map.of("domain/Book.java", BOOK))).isEmpty();
    }

    @Test
    void removingTheLastReadWarnsOnTheUntouchedAnnotation() throws Exception {
        List<LintDiff.Change> changes = diff(Map.of("domain/Book.java", BOOK, "service/BookService.java", SERVICE),
                Map.of("domain/Book.java", BOOK, "service/BookService.java", "package com.x.service; class BookService { }"));
        assertThat(changes).singleElement().satisfies(c -> {
            assertThat(c.kind()).isEqualTo(NO_LONGER_READ);
            assertThat(c.warning()).isTrue();
            assertThat(c.association()).isEqualTo("Book.publisher");
            assertThat(c.site().line()).isEqualTo(6);
            assertThat(c.message()).contains("read before this change, at BookService.java:3")
                    .endsWith("-> fetch = FetchType.LAZY");
        });
    }

    @Test
    void aNewNeverReadAssociationWarnsANewReadOneIsANotice() throws Exception {
        String before = BOOK.replace("    @ManyToOne\n    private Shelf shelf;\n", "")
                .replace("    @ManyToOne\n    private Publisher publisher;\n", "");
        List<LintDiff.Change> changes = diff(Map.of("domain/Book.java", before),
                Map.of("domain/Book.java", BOOK, "service/BookService.java", SERVICE));
        assertThat(changes).extracting(LintDiff.Change::kind, LintDiff.Change::association, LintDiff.Change::warning)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple(NEW, "Book.shelf", true),
                        org.assertj.core.groups.Tuple.tuple(NEW, "Book.publisher", false));
    }

    @Test
    void aNewReadIsANoticeOnTheNewCall() throws Exception {
        List<LintDiff.Change> changes = diff(Map.of("domain/Book.java", BOOK),
                Map.of("domain/Book.java", BOOK, "service/BookService.java", SERVICE));
        assertThat(changes).singleElement().satisfies(c -> {
            assertThat(c.kind()).isEqualTo(NOW_READ);
            assertThat(c.warning()).isFalse();
            assertThat(c.site().file()).endsWith("service/BookService.java");
            assertThat(c.message()).contains("JOIN FETCH");
        });
    }

    @Test
    void returningTheEntityFromAControllerIsANoticeOnTheController() throws Exception {
        String controller = """
                package com.x.web;
                @RestController
                class BookController {
                    @GetMapping("/books/{id}")
                    public com.x.domain.Book get(long id) { return null; }
                }
                """;
        List<LintDiff.Change> changes = diff(Map.of("domain/Book.java", BOOK),
                Map.of("domain/Book.java", BOOK, "web/BookController.java", controller));
        assertThat(changes).hasSize(2).allSatisfy(c -> {
            assertThat(c.kind()).isEqualTo(NOW_UNDETERMINED);
            assertThat(c.site().file()).endsWith("web/BookController.java");
            assertThat(c.site().line()).isEqualTo(5);
        });
    }

    @Test
    void theFixIsANotice() throws Exception {
        List<LintDiff.Change> changes = diff(Map.of("domain/Book.java", BOOK),
                Map.of("domain/Book.java", BOOK.replace("@ManyToOne\n    private Shelf", "@ManyToOne(fetch = FetchType.LAZY)\n    private Shelf")));
        assertThat(changes).singleElement().satisfies(c -> {
            assertThat(c.kind()).isEqualTo(NO_LONGER_EAGER);
            assertThat(c.site()).isNull();
            assertThat(c.warning()).isFalse();
        });
    }

    @Test
    void githubAnnotationsMarkdownAndExitCode() throws Exception {
        Path base = tree("base", Map.of("domain/Book.java", BOOK, "service/BookService.java", SERVICE));
        Path head = tree("head", Map.of("domain/Book.java", BOOK));
        Path out = dir.resolve("out");
        PrintStream stdout = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        int rc;
        try {
            System.setOut(new PrintStream(captured, true, java.nio.charset.StandardCharsets.UTF_8));
            rc = LintCommand.run(Map.of("source", head.toString(), "base", base.toString(), "out", out.toString(),
                    "format", "github", "fail-on", "never-read"));
        } finally {
            System.setOut(stdout);
        }
        assertThat(rc).isEqualTo(1);
        String annotation = captured.toString(java.nio.charset.StandardCharsets.UTF_8).lines()
                .filter(l -> l.startsWith("::warning ")).findFirst().orElseThrow();
        assertThat(annotation).startsWith("::warning file=").contains("src/main/java/com/x/domain/Book.java,line=6,")
                .contains("title=FlairQuery lint%3A no longer read::Book.publisher");
        assertThat(Files.readString(out.resolve("lint-diff.md"))).contains("| ⚠️ | NO_LONGER_READ | `Book.publisher` |");
        JsonNode json = new ObjectMapper().readTree(out.resolve("lint-diff.json").toFile());
        assertThat(json.get(0).path("level").asText()).isEqualTo("warning");
        assertThat(LintCommand.run(Map.of("source", head.toString(), "base", base.toString(), "out", out.toString())))
                .isZero();
    }

    @Test
    void theEndpointsLoadingTheAssociationAreNamed() throws Exception {
        String controller = """
                package com.x.web;
                @RestController
                class BookController {
                    private final com.x.service.BookRepository books;
                    private final com.x.service.BookService service;
                    @GetMapping("/books") public int list() { return books.findAll().size(); }
                    @GetMapping("/books/{id}") public String one(long id) { return service.name(books.findById(id).get()); }
                }
                """;
        String repository = "package com.x.service; public interface BookRepository extends JpaRepository<com.x.domain.Book, Long> { }";
        Map<String, String> before = Map.of("domain/Book.java", BOOK, "service/BookService.java", SERVICE,
                "service/BookRepository.java", repository, "web/BookController.java", controller);
        Map<String, String> after = new java.util.HashMap<>(before);
        after.put("service/BookService.java", "package com.x.service; class BookService { String name(com.x.domain.Book b) { return \"\"; } }");
        Path b = tree("base", before);
        Path h = tree("head", after);
        EndpointLint lb = new EndpointLint(b, List.of());
        EndpointLint lh = new EndpointLint(h, List.of());
        List<LintDiff.Change> changes = LintDiff.compare(lb.application(), lh.application(), lb.run(), lh.run());
        assertThat(changes).singleElement().satisfies(c -> {
            assertThat(c.kind()).isEqualTo(NO_LONGER_READ);
            assertThat(c.endpoints()).containsExactly(Map.entry("GET /books", EagerLint.Verdict.NEVER_READ),
                    Map.entry("GET /books/{id}", EagerLint.Verdict.NEVER_READ));
            assertThat(c.message()).endsWith("\nEndpoints: never read on GET /books, GET /books/{id}."
                    + " Changed by this change: GET /books/{id} read -> never read.");
        });
    }

    @Test
    void endpointSummary() {
        var never = EagerLint.Verdict.NEVER_READ;
        var read = EagerLint.Verdict.READ;
        assertThat(LintDiff.endpoints(Map.of(), Map.of())).isEqualTo("Endpoints: none loads it.");
        assertThat(LintDiff.endpoints(new java.util.TreeMap<>(Map.of("GET /a", never, "GET /b", read)), Map.of("GET /c", read)))
                .isEqualTo("Endpoints: never read on GET /a; read on GET /b. Changed by this change: GET /c no longer loads it.");
        assertThat(LintDiff.endpoints(Map.of(), Map.of("GET /c", read)))
                .isEqualTo("Endpoints: none loads it any more. Changed by this change: GET /c no longer loads it.");
    }

    @Test
    void annotationEscaping() {
        assertThat(LintCommand.data("a%b\nc")).isEqualTo("a%25b%0Ac");
        assertThat(LintCommand.property("x: y, z")).isEqualTo("x%3A y%2C z");
    }
}
