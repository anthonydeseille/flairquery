package io.github.anthonydeseille.flairquery.analyzer.lint;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.anthonydeseille.flairquery.analyzer.lint.EagerLint.Verdict;
import io.github.anthonydeseille.flairquery.analyzer.lint.EndpointLint.Report;
import io.github.anthonydeseille.flairquery.analyzer.lint.EndpointLint.Use;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static io.github.anthonydeseille.flairquery.analyzer.lint.EagerLint.Verdict.NEVER_READ;
import static io.github.anthonydeseille.flairquery.analyzer.lint.EagerLint.Verdict.READ;
import static io.github.anthonydeseille.flairquery.analyzer.lint.EagerLint.Verdict.UNDETERMINED;
import static org.assertj.core.api.Assertions.assertThat;

/** The same association seen from several endpoints; no classpath, so Spring's types are unknown. */
class EndpointLintTest {

    @TempDir
    Path app;

    void write(String cls, String code) throws Exception {
        Path p = app.resolve("src/main/java/com/x/" + cls + ".java");
        Files.createDirectories(p.getParent());
        Files.writeString(p, "package com.x;\nimport java.util.*;\n" + code);
    }

    @BeforeEach
    void domain() throws Exception {
        write("Publisher", "@Entity public class Publisher { @Id Long id; String name; public String getName() { return name; } }");
        write("Author", """
                @Entity public class Author {
                    @Id Long id;
                    @OneToMany(mappedBy = "author") private List<Book> books;
                    public List<Book> getBooks() { return books; }
                }
                """);
        write("Book", """
                @Entity public class Book {
                    @Id Long id; String title;
                    @ManyToOne(fetch = FetchType.LAZY) private Author author;
                    @ManyToOne private Publisher publisher;
                    public Book() { }
                    public Book(Publisher publisher) { this.publisher = publisher; }
                    public String getTitle() { return title; }
                    public Publisher getPublisher() { return publisher; }
                    public String label() { return title + publisher.getName(); }
                }
                """);
        write("BookRepository", """
                public interface BookRepository extends JpaRepository<Book, Long> {
                    List<Book> findPage(Pageable p);
                    @Query("select new com.x.TitleDto(b.title) from Book b") List<TitleDto> titles();
                }
                """);
        write("AuthorRepository", "public interface AuthorRepository extends JpaRepository<Author, Long> { }");
        write("TitleDto", "public record TitleDto(String title) { }");
    }

    /** One controller with these members, on an injected BookRepository {@code books}. */
    Use use(String members) throws Exception {
        write("BookController", "@RestController @RequestMapping(\"/books\") class BookController {\n"
                + "    private final BookRepository books;\n    private final AuthorRepository authors;\n" + members + "\n}\n");
        return report("GET /books").uses().stream().findFirst().orElse(null);
    }

    Report report(String endpoint) throws Exception {
        return new EndpointLint(app, List.of()).run().stream().filter(r -> r.endpoint().equals(endpoint)).findFirst().orElseThrow();
    }

    @Test
    void verdictsDifferPerEndpointThroughTheServiceInterface() throws Exception {
        write("BookService", "public interface BookService { List<String> titles(); String publisher(long id); }");
        write("BookServiceImpl", """
                @Service class BookServiceImpl implements BookService {
                    private final BookRepository books;
                    public List<String> titles() { return books.findPage(PageRequest.of(0, 10)).stream().map(b -> b.getTitle()).toList(); }
                    public String publisher(long id) {
                        Book b = books.findById(id).orElseThrow();
                        return b.getPublisher().getName();
                    }
                }
                """);
        write("BookController", """
                @RestController @RequestMapping("/books") class BookController {
                    private final BookService service;
                    @GetMapping List<String> list() { return service.titles(); }
                    @GetMapping("/{id}") String one(@PathVariable long id) { return service.publisher(id); }
                }
                """);
        Use list = report("GET /books").uses().get(0);
        assertThat(list.verdict()).isEqualTo(NEVER_READ);
        assertThat(list.load().via()).isEqualTo("BookRepository.findPage");
        assertThat(list.load().site().file()).endsWith("BookServiceImpl.java");
        Use one = report("GET /books/{id}").uses().get(0);
        assertThat(one.verdict()).isEqualTo(READ);
        assertThat(one.load().via()).isEqualTo("BookRepository.findById");
        assertThat(one.reads()).singleElement().satisfies(r -> {
            assertThat(r.byName()).isFalse();
            assertThat(r.site().line()).isEqualTo(8);
        });
        List<Report> all = new EndpointLint(app, List.of()).run();
        assertThat(EndpointLintCommand.candidate(all.get(0), list, all, null))
                .isEqualTo("fetch = FetchType.LAZY; LAZY applies to the whole application: check the fetch of GET /books/{id}");
    }

    @Test
    void aDtoProjectionLoadsNoEntity() throws Exception {
        assertThat(use("@GetMapping List<TitleDto> list() { return books.titles(); }")).isNull();
        assertThat(report("GET /books").loads()).isEmpty();
    }

    @Test
    void countAndExistsLoadNoEntity() throws Exception {
        assertThat(use("@GetMapping long list() { return books.existsById(1L) ? books.count() : 0; }")).isNull();
    }

    @Test
    void aReadThroughAMethodReferenceAMapperOrAConstructor() throws Exception {
        assertThat(use("@GetMapping List<?> list() { return books.findAll().stream().map(Book::getPublisher).toList(); }").verdict())
                .isEqualTo(READ);
        write("Mapper1", "class Mapper1 { static String dto(Book b) { return b.getPublisher().getName(); } }");
        assertThat(use("@GetMapping List<?> list() { return books.findAll().stream().map(Mapper1::dto).toList(); }").verdict())
                .isEqualTo(READ);
        write("BookDto", "class BookDto { String p; BookDto(Book b) { p = b.getPublisher().getName(); } }");
        assertThat(use("@GetMapping List<?> list() { return books.findAll().stream().map(b -> new BookDto(b)).toList(); }").verdict())
                .isEqualTo(READ);
        assertThat(use("@GetMapping List<?> list() { return books.findAll().stream().map(BookDto::new).toList(); }").verdict())
                .isEqualTo(READ);
    }

    @Test
    void theEntityReadingItsOwnFieldIsAReadButItsConstructorIsNot() throws Exception {
        assertThat(use("@GetMapping String list() { Book b = books.findById(1L).get(); return b.label(); }").verdict()).isEqualTo(READ);
        assertThat(use("@GetMapping int list() { new Book(null); return books.findAll().size(); }").verdict()).isEqualTo(NEVER_READ);
    }

    @Test
    void anUnknownReceiverIsMatchedByNameAndSaysSo() throws Exception {
        Use u = use("private External ext;\n@GetMapping List<?> list() { return ext.wrap(books.findAll()).map(b -> b.getPublisher()); }");
        assertThat(u.verdict()).isEqualTo(READ);
        assertThat(u.reads()).allMatch(EndpointLint.Read::byName);
    }

    @Test
    void elementsOfCollectionsOptionalsAndVarAreTypedWithoutAClasspath() throws Exception {
        for (String body : List.of(
                "return books.findAll().stream().filter(b -> b.getPublisher() != null).count();",
                "var all = books.findAll(); all.forEach(b -> b.getPublisher()); return 0;",
                "var b = books.findById(1L).orElseThrow(); b.getPublisher(); return 0;",
                "return books.findAll(PageRequest.of(0, 1)).getContent().getFirst().getPublisher() == null ? 0 : 1;")) {
            Use u = use("@GetMapping long list() { " + body + " }");
            assertThat(u.verdict()).as(body).isEqualTo(READ);
            assertThat(u.reads()).as(body).noneMatch(EndpointLint.Read::byName);
        }
    }

    @Test
    void theSameGetterOnAnotherKnownClassIsNotARead() throws Exception {
        write("Form", "class Form { String publisher; String getPublisher() { return publisher; } }");
        assertThat(use("@GetMapping String list(Form f) { books.findAll(); return f.getPublisher(); }").verdict()).isEqualTo(NEVER_READ);
    }

    @Test
    void anEntityLoadedThroughAReadAssociationLoadsItsOwnEager() throws Exception {
        Use u = use("@GetMapping int list() { Author a = authors.findById(1L).get(); return a.getBooks().size(); }");
        assertThat(u.verdict()).isEqualTo(NEVER_READ);
        assertThat(u.load().via()).isEqualTo("Author.books, read");
        assertThat(use("@GetMapping int list() { return authors.findAll().size(); }")).isNull();
    }

    @Test
    void returnedEntityAndReflectionMapperAreUndetermined() throws Exception {
        assertThat(use("@GetMapping List<Book> list() { return books.findAll(); }").verdict()).isEqualTo(UNDETERMINED);
        assertThat(use("private final ModelMapper mapper;\n@GetMapping Object list() { Book b = books.findById(1L).get(); "
                + "return mapper.map(b, TitleDto.class); }").verdict()).isEqualTo(UNDETERMINED);
    }

    @Test
    void entityManagerQueries() throws Exception {
        assertThat(use("private EntityManager em;\n@GetMapping String list() { return em.find(Book.class, 1L).getTitle(); }")
                .load().via()).isEqualTo("EntityManager.find");
    }

    @Test
    void pathsFromConstantsAndSelection() throws Exception {
        write("Api", "class Api { static final String V1 = \"/v1\"; }");
        write("C", "@RestController @RequestMapping(Api.V1 + \"/things\") class C {\n"
                + "@PostMapping({\"\", \"/bulk\"}) void a() { }\n"
                + "@RequestMapping(value = \"/{id}\", method = RequestMethod.PUT) void b() { } }");
        List<String> names = new EndpointLint(app, List.of()).run().stream().map(Report::endpoint).toList();
        assertThat(names).containsExactlyInAnyOrder("POST /v1/things", "POST /v1/things/bulk", "PUT /v1/things/{id}");
        assertThat(EndpointLint.matching(names, "/v1/things")).containsExactly("POST /v1/things");
        assertThat(EndpointLint.matching(names, "put /v1/things/42?x=1")).containsExactly("PUT /v1/things/{id}");
        assertThat(EndpointLint.matching(names, "POST /v1/things/bulk")).containsExactly("POST /v1/things/bulk");
        assertThat(EndpointLint.matching(names, "GET /v1/things")).isEmpty();
    }

    @Test
    void theMeasuredReadRatioPicksTheFix() throws Exception {
        Use u = use("@GetMapping List<?> list() { return books.findAll().stream().map(Book::getPublisher).toList(); }");
        Report r = report("GET /books");
        List<Report> all = List.of(r);
        JsonNode profile = new ObjectMapper().readTree("""
                {"profiles": [{"endpoint": "GET /books", "entities": [
                  {"entity": "com.x.Book", "perRequest": 50, "attributes": [{"name": "publisher", "readRatio": 0.95}]},
                  {"entity": "com.x.Publisher", "perRequest": 44.5, "attributes": []}]}]}""");
        EndpointLintCommand.Measured m = EndpointLintCommand.measured(profile, "GET /books", u);
        assertThat(m).isEqualTo(new EndpointLintCommand.Measured(0.95, 50, 44.5));
        assertThat(EndpointLintCommand.measured(profile, "GET /other", u)).isNull();
        assertThat(EndpointLintCommand.candidate(r, u, all, m)).contains("LAZY + JOIN FETCH");
        assertThat(EndpointLintCommand.candidate(r, u, all, new EndpointLintCommand.Measured(0.5, 50, 5))).contains("@BatchSize");
        assertThat(EndpointLintCommand.candidate(r, u, all, new EndpointLintCommand.Measured(0.05, 50, 5))).contains("occasional");
        assertThat(EndpointLintCommand.candidate(r, u, all, null)).contains("--agent URL");
    }

    /** Section.parent and Path.getParent(): seen on a real application. */
    @Test
    void theWholeApplicationIgnoresTheSameGetterOnAnotherKnownClass() throws Exception {
        write("Section", "@Entity public class Section { @Id Long id; @ManyToOne private Section parent; "
                + "@ManyToOne private Publisher source; public Section getParent() { return parent; } public Publisher getSource() { return source; } }");
        write("Files2", """
                class Files2 {
                    void a(java.nio.file.Path p) { p
                        .getParent(); }
                    Object b(java.util.EventObject e) { return e.getSource(); }
                    Object c(Unknown u) { return u.section().getSource(); }
                }
                """);
        assertThat(new EagerLint(app).run()).filteredOn(f -> f.association().equals("Section.parent"))
                .extracting(EagerLint.Finding::verdict).containsExactly(READ);
        Map<String, Verdict> typed = new java.util.HashMap<>();
        new EndpointLint(app, List.of()).application().forEach(f -> typed.put(f.association(), f.verdict()));
        assertThat(typed).containsEntry("Section.parent", NEVER_READ).containsEntry("Section.source", READ);
        write("Up", "class Up { Section up(Section s) { return s.getParent(); } }");
        assertThat(new EndpointLint(app, List.of()).application()).filteredOn(f -> f.association().equals("Section.parent"))
                .singleElement().satisfies(f -> assertThat(f.reads()).singleElement()
                        .satisfies(s -> assertThat(s.file()).endsWith("Up.java")));
    }

    /** Optional.filter's parameter is a "? super Shelf": the read belongs to Shelf, not to Book. */
    @Test
    void aLambdaParameterIsTypedThroughItsWildcard() throws Exception {
        write("Shelf", "@Entity public class Shelf { @Id Long id; @ManyToOne private Publisher publisher; "
                + "public Publisher getPublisher() { return publisher; } }");
        write("ShelfRepository", "public interface ShelfRepository extends JpaRepository<Shelf, Long> { Optional<Shelf> findByCode(String c); }");
        use("private final ShelfRepository shelves;\n@GetMapping int list() { "
                + "shelves.findByCode(\"a\").filter(s -> s.getPublisher() != null); return books.findAll().size(); }");
        assertThat(report("GET /books").uses()).extracting(u -> u.association().association() + " " + u.verdict())
                .containsExactlyInAnyOrder("Shelf.publisher READ", "Book.publisher NEVER_READ");
    }

    @Test
    void anotherClassNamedLikeTheEntityHidesNothing() throws Exception {
        write("ACommands", "interface ACommands { record Book(String title) { } }");
        assertThat(use("@GetMapping String list() { Book b = books.findById(1L).get(); return b.label(); }").verdict()).isEqualTo(READ);
        assertThat(use("@GetMapping int list() { return books.findAll().size(); }").verdict()).isEqualTo(NEVER_READ);
    }

    /** Ground truth: the endpoints on which the agent reports USELESS_EAGER are the ones found statically. */
    @Test
    void demoApp() throws Exception {
        List<Report> reports = new EndpointLint(Path.of("../demo-app"), List.of()).run();
        assertThat(reports).extracting(Report::endpoint).containsExactlyInAnyOrder("GET /authors", "GET /authors/with-books",
                "GET /books", "GET /books/titles", "GET /publishers/{id}", "GET /reviews/search", "GET /reviews/ranking");
        JsonNode findings = new ObjectMapper().readTree(Path.of("src/test/resources/fixtures/agent-findings.json").toFile());
        List<String> runtime = new java.util.ArrayList<>();
        findings.path("findings").forEach(f -> {
            if (f.path("kind").asText().equals("USELESS_EAGER")) runtime.add(f.path("endpoint").asText());
        });
        assertThat(reports.stream().filter(r -> !r.uses().isEmpty())).allSatisfy(r -> assertThat(r.uses()).singleElement()
                .satisfies(u -> assertThat(u.association().association() + " " + u.verdict())
                        .isEqualTo("Book.publisher " + Verdict.NEVER_READ)));
        assertThat(reports.stream().filter(r -> !r.uses().isEmpty()).map(Report::endpoint)).containsExactlyInAnyOrderElementsOf(runtime);
        assertThat(reports.stream().filter(r -> r.loads().isEmpty()).map(Report::endpoint))
                .containsExactlyInAnyOrder("GET /publishers/{id}", "GET /reviews/search", "GET /reviews/ranking");
    }

    @Test
    void command() throws Exception {
        use("@GetMapping int list() { return books.findAll().size(); }");
        Path out = app.resolve("out");
        Map<String, String> opt = Map.of("source", app.toString(), "out", out.toString(), "endpoint", "GET /books");
        assertThat(LintCommand.run(opt)).isZero();
        JsonNode j = new ObjectMapper().readTree(out.resolve("lint-endpoint.json").toFile());
        assertThat(j.get(0).path("associations").get(0).path("verdict").asText()).isEqualTo("NEVER_READ");
        Map<String, String> strict = new java.util.HashMap<>(opt);
        strict.put("fail-on", "never-read");
        assertThat(LintCommand.run(strict)).isEqualTo(1);
        strict.put("endpoint", "GET /nothing");
        assertThat(LintCommand.run(strict)).isEqualTo(2);
    }
}
