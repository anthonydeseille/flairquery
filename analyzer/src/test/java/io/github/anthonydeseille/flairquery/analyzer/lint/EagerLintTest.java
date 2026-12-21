package io.github.anthonydeseille.flairquery.analyzer.lint;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

class EagerLintTest {

    @TempDir
    Path app;

    static final String PKG = "src/main/java/com/x/";

    void write(String rel, String code) throws Exception {
        Path p = app.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, code);
    }

    void entities() throws Exception {
        write(PKG + "domain/Book.java", """
                package com.x.domain;
                import jakarta.persistence.*;
                /** {@code @ManyToOne} in a comment is ignored. */
                @Entity
                public class Book {
                    @Id Long id;
                    @ManyToOne(fetch = FetchType.LAZY)
                    @JoinColumn(name = "author_id")
                    private Author author;
                    // TRAP: @ManyToOne EAGER by default
                    @ManyToOne
                    @JoinColumn(name = "publisher_id")
                    private Publisher publisher;
                    @ManyToOne(optional = false, fetch = FetchType.EAGER)
                    private Shelf shelf;
                    public Author getAuthor() { return author; }
                    public Publisher getPublisher() { return publisher; }
                    public Shelf getShelf() { return this.shelf; }
                }
                """);
        write(PKG + "domain/Author.java", """
                package com.x.domain;
                import jakarta.persistence.*;
                import java.util.List;
                @Entity
                public class Author {
                    @Id Long id;
                    @OneToMany(mappedBy = "author")
                    private List<Book> books;
                    public List<Book> getBooks() { return books; }
                }
                """);
        write(PKG + "domain/Publisher.java", """
                package com.x.domain;
                import jakarta.persistence.*;
                @Entity
                public class Publisher { @Id Long id; String name; public String getName() { return name; } }
                """);
        write(PKG + "domain/Shelf.java", """
                package com.x.domain;
                import jakarta.persistence.*;
                @Entity
                public class Shelf { @Id Long id; }
                """);
    }

    Map<String, EagerLint.Finding> lint() {
        return new EagerLint(app).run().stream()
                .collect(java.util.stream.Collectors.toMap(EagerLint.Finding::association, f -> f));
    }

    @Test
    void lazyAndCollectionsAreIgnoredDefaultAndExplicitEagerAreReported() throws Exception {
        entities();
        Map<String, EagerLint.Finding> f = lint();
        assertThat(f).containsOnlyKeys("Book.publisher", "Book.shelf");
        assertThat(f.get("Book.publisher").explicit()).isFalse();
        assertThat(f.get("Book.publisher").declaration().line()).isEqualTo(11);
        assertThat(f.get("Book.publisher").target()).isEqualTo("Publisher");
        assertThat(f.get("Book.shelf").explicit()).isTrue();
        assertThat(f.get("Book.publisher").verdict()).isEqualTo(NEVER_READ);
        assertThat(f.get("Book.publisher").candidateFix()).isEqualTo("fetch = FetchType.LAZY");
        assertThat(f.get("Book.publisher").id()).isEqualTo("eager-book-publisher");
    }

    @Test
    void aGetterCallOrMethodReferenceIsARead() throws Exception {
        entities();
        write(PKG + "service/BookService.java", """
                package com.x.service;
                class BookService {
                    String name(com.x.domain.Book b) {
                        return b.getPublisher()
                                .getName();
                    }
                    Object shelves(java.util.List<com.x.domain.Book> l) { return l.stream().map(com.x.domain.Book::getShelf).toList(); }
                }
                """);
        Map<String, EagerLint.Finding> f = lint();
        assertThat(f.get("Book.publisher").verdict()).isEqualTo(READ);
        assertThat(f.get("Book.publisher").reads()).extracting(EagerLint.Site::file, EagerLint.Site::line)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(PKG + "service/BookService.java", 4));
        assertThat(f.get("Book.shelf").verdict()).isEqualTo(READ);
        assertThat(f.get("Book.shelf").candidateFix()).contains("runtime profile");
    }

    @Test
    void testSourcesAndBuildOutputDoNotCount() throws Exception {
        entities();
        write("src/test/java/com/x/BookTest.java", "class BookTest { Object p(com.x.domain.Book b) { return b.getPublisher(); } }");
        write("target/generated-sources/com/x/Gen.java", "class Gen { Object p(com.x.domain.Book b) { return b.getPublisher(); } }");
        assertThat(lint().get("Book.publisher").verdict()).isEqualTo(NEVER_READ);
    }

    @Test
    void theEntityReadingItsOwnFieldIsARead() throws Exception {
        entities();
        Files.writeString(app.resolve(PKG + "domain/Book.java"), Files.readString(app.resolve(PKG + "domain/Book.java"))
                .replace("public Shelf getShelf()", "public String label() { return publisher.getName() + getShelf(); }\n    public Shelf getShelf()"));
        Map<String, EagerLint.Finding> f = lint();
        assertThat(f.get("Book.publisher").verdict()).isEqualTo(READ);
        assertThat(f.get("Book.shelf").verdict()).isEqualTo(READ);
    }

    @Test
    void anEntityReturnedByARestControllerIsUndeterminedEvenThroughAnotherEntity() throws Exception {
        entities();
        write(PKG + "web/AuthorController.java", """
                package com.x.web;
                import com.x.domain.Author;
                @RestController
                @RequestMapping("/authors")
                class AuthorController {
                    @GetMapping("/{id}")
                    public ResponseEntity<Author> get(@PathVariable long id) { return null; }
                }
                """);
        Map<String, EagerLint.Finding> f = lint();
        assertThat(f.get("Book.publisher").verdict()).isEqualTo(UNDETERMINED);
        assertThat(f.get("Book.publisher").undetermined()).singleElement().satisfies(s -> {
            assertThat(s.line()).isEqualTo(7);
            assertThat(s.detail()).contains("returns Author serialized by Jackson, through Author -> Book");
        });
    }

    @Test
    void jsonIgnoreCutsTheSerialization() throws Exception {
        entities();
        Files.writeString(app.resolve(PKG + "domain/Book.java"), Files.readString(app.resolve(PKG + "domain/Book.java"))
                .replace("    @ManyToOne\n", "    @JsonIgnore\n    @ManyToOne\n"));
        write(PKG + "web/BookController.java", """
                package com.x.web;
                @RestController
                class BookController {
                    @GetMapping
                    public java.util.List<Book> list() { return null; }
                }
                """);
        Map<String, EagerLint.Finding> f = lint();
        assertThat(f.get("Book.publisher").verdict()).isEqualTo(NEVER_READ);
        assertThat(f.get("Book.shelf").verdict()).isEqualTo(UNDETERMINED);
    }

    @Test
    void aReflectionMapperOnAnEntityReachingTheOwnerIsUndetermined() throws Exception {
        entities();
        write(PKG + "web/Mapping.java", """
                package com.x.web;
                import org.modelmapper.ModelMapper;
                class Mapping {
                    private final ModelMapper mapper = new ModelMapper();
                    Object dto(com.x.domain.Author a) { return mapper.map(a, Object.class); }
                }
                """);
        EagerLint.Finding f = lint().get("Book.publisher");
        assertThat(f.verdict()).isEqualTo(UNDETERMINED);
        assertThat(f.undetermined()).singleElement().satisfies(s -> assertThat(s.detail())
                .startsWith("reflection mapper on Author (reaches Book through Author -> Book)"));
    }

    @Test
    void lombokToStringIncludingTheFieldIsUndeterminedUnlessExcluded() throws Exception {
        write(PKG + "domain/Book.java", """
                package com.x.domain;
                @lombok.Data
                @Entity
                public class Book {
                    @ManyToOne private Publisher publisher;
                    @ToString.Exclude @EqualsAndHashCode.Exclude
                    @ManyToOne private Shelf shelf;
                }
                """);
        Map<String, EagerLint.Finding> f = lint();
        assertThat(f.get("Book.publisher").verdict()).isEqualTo(UNDETERMINED);
        assertThat(f.get("Book.publisher").undetermined().get(0).detail()).contains("Lombok @Data");
        assertThat(f.get("Book.shelf").verdict()).isEqualTo(NEVER_READ);
    }

    @Test
    void propertyAccessAndInverseOneToOne() throws Exception {
        write(PKG + "domain/User.java", """
                package com.x.domain;
                @Entity
                public class User {
                    private Profile profile;
                    @OneToOne(mappedBy = "user")
                    public Profile getProfile() { return profile; }
                }
                """);
        EagerLint.Finding f = lint().get("User.profile");
        assertThat(f.inverse()).isTrue();
        assertThat(f.verdict()).isEqualTo(NEVER_READ);
        assertThat(f.candidateFix()).contains("bytecode enhancement");
    }

    @Test
    void otherClassesDeclaringTheSameGetterAreNamed() throws Exception {
        entities();
        write(PKG + "web/BookDto.java", """
                package com.x.web;
                class BookDto { String publisher; public String getPublisher() { return publisher; } }
                """);
        write(PKG + "web/Use.java", "package com.x.web; class Use { Object p(BookDto d) { return d.getPublisher(); } }");
        EagerLint.Finding f = lint().get("Book.publisher");
        assertThat(f.verdict()).isEqualTo(READ);
        assertThat(f.sameGetter()).containsExactly("BookDto");
    }

    /** Ground truth: the demo app's only EAGER association is trap 2, {@code Book.publisher}, never read. */
    @Test
    void demoApp() throws Exception {
        List<EagerLint.Finding> findings = new EagerLint(Path.of("../demo-app")).run();
        assertThat(findings).singleElement().satisfies(f -> {
            assertThat(f.association()).isEqualTo("Book.publisher");
            assertThat(f.verdict()).isEqualTo(NEVER_READ);
            assertThat(f.explicit()).isFalse();
        });
    }

    @Test
    void commandWritesJsonAndFailsOnNeverReadWhenAsked() throws Exception {
        entities();
        Path out = app.resolve("out");
        assertThat(LintCommand.run(Map.of("source", app.toString(), "out", out.toString()))).isZero();
        JsonNode json = new ObjectMapper().readTree(out.resolve("lint.json").toFile());
        assertThat(json.path("findings").get(0).path("association").asText()).isEqualTo("Book.publisher");
        assertThat(json.path("findings").get(0).path("verdict").asText()).isEqualTo("NEVER_READ");
        assertThat(LintCommand.run(Map.of("source", app.toString(), "out", out.toString(), "fail-on", "never-read")))
                .isEqualTo(1);
        assertThat(LintCommand.run(Map.of("out", out.toString()))).isEqualTo(2);
    }
}
