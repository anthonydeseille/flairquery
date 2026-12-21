package io.github.anthonydeseille.flairquery.analyzer.lint;

import io.github.anthonydeseille.flairquery.analyzer.code.SourceLocator;
import io.github.anthonydeseille.flairquery.analyzer.fix.LazyAssociationFix;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Static EAGER analysis: the to-one associations of the entities left EAGER (the JPA default of {@code @ManyToOne}
 * and {@code @OneToOne}, or an explicit {@code fetch = FetchType.EAGER}) and whether the application reads them.
 * Text-based like {@link SourceLocator}: no compilation, comments ignored, test sources ignored.
 *
 * <p>Three answers per association:</p>
 * <ul>
 *   <li>{@link Verdict#READ}: its getter is called somewhere ({@code .getPublisher()}, {@code Book::getPublisher}),
 *   or the entity navigates the field itself ({@code publisher.getName()});</li>
 *   <li>{@link Verdict#UNDETERMINED}: no call, but the field can be read by reflection: the entity (or one that
 *   reaches it through its associations) returned by a REST controller and serialized by Jackson, a reflection
 *   mapper (ModelMapper, {@code BeanUtils.copyProperties}, MapStruct, {@code ObjectMapper.convertValue}) in a
 *   file handling it, a Lombok {@code toString} / {@code equals} including the field;</li>
 *   <li>{@link Verdict#NEVER_READ}: none of the above; {@code fetch = FetchType.LAZY} is the candidate fix.</li>
 * </ul>
 * A getter name is matched without its receiver's type: a call to a method of the same name on another class
 * counts as a read (a missed EAGER, never a wrong LAZY), and the other declaring classes are listed;
 * {@link EndpointLint#application()} then removes the calls whose receiver is known to be another class.
 * The runtime profile chooses the fix of a read association, the prover decides.
 */
public final class EagerLint {

    public enum Verdict { NEVER_READ, UNDETERMINED, READ }

    /** A place in the source: file relative to the analyzed root, 1-based line, and what was found there. */
    public record Site(String file, int line, String detail) { }

    public record Finding(String entity, String field, String annotation, boolean explicit, boolean inverse,
                          String target, Site declaration, Verdict verdict, List<Site> reads,
                          List<Site> undetermined, List<String> sameGetter) {
        public String association() { return entity + "." + field; }
        public String id() { return "eager-" + slug(entity) + "-" + slug(field); }
        public String getter() { return "get" + Character.toUpperCase(field.charAt(0)) + field.substring(1); }

        /** The candidate fix before any runtime measurement. */
        public String candidateFix() {
            String lazy = inverse
                    ? "fetch = FetchType.LAZY, effective on this inverse @OneToOne only with bytecode enhancement"
                    + " (or @MapsId on the owning side)"
                    : "fetch = FetchType.LAZY";
            return switch (verdict) {
                case NEVER_READ -> lazy;
                case READ -> lazy + ", plus JOIN FETCH / @EntityGraph / @BatchSize where it is read, or keep EAGER:"
                        + " chosen from the runtime profile";
                case UNDETERMINED -> "unknown statically: the runtime profile tells whether it is read";
            };
        }
    }

    static final Pattern ENTITY = Pattern.compile(
            "@(?:(?:jakarta|javax)\\.persistence\\.)?(?:Entity|MappedSuperclass|Embeddable)\\b(?!\\s*\\.)");
    static final Pattern ASSOCIATION = Pattern.compile(
            "@(?:(?:jakarta|javax)\\.persistence\\.)?(ManyToOne|OneToOne|OneToMany|ManyToMany|ElementCollection)\\b"
                    + "(\\s*\\((?:[^()]|\\([^()]*\\))*\\))?");
    static final Pattern ANNOTATION = Pattern.compile(
            "@[\\w.]+(?:\\s*\\((?:[^()]|\\((?:[^()]|\\([^()]*\\))*\\))*\\))?");
    static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_$][\\w$]*");
    static final Set<String> MODIFIERS = Set.of("private", "protected", "public", "final", "transient", "static",
            "abstract", "synchronized", "volatile", "default");
    static final Pattern JSON_IGNORED = Pattern.compile("@(?:[\\w.]*\\.)?(?:JsonIgnore|JsonBackReference)\\b(?!Properties)");
    static final Pattern CONTROLLER = Pattern.compile("@(?:[\\w.]*\\.)?RestController\\b");
    static final Pattern MAPPING = Pattern.compile(
            "@(?:[\\w.]*\\.)?(?:Get|Post|Put|Delete|Patch|Request)Mapping\\b(?:\\s*\\((?:[^()]|\\([^()]*\\))*\\))?");
    static final Pattern REFLECTION_MAPPER = Pattern.compile(
            "\\bModelMapper\\b|\\bBeanUtils\\s*\\.\\s*copyProperties\\b|\\bPropertyUtils\\s*\\.|\\bDozerBeanMapper\\b"
                    + "|^import\\s+org\\.mapstruct\\.|\\.\\s*(?:convertValue|valueToTree|writeValueAsString|writeValueAsBytes)\\s*\\(",
            Pattern.MULTILINE);
    static final Pattern LOMBOK_CLASS = Pattern.compile(
            "@(?:lombok\\.)?(Data|ToString|EqualsAndHashCode)\\b(?!\\s*\\.)(\\s*\\((?:[^()]|\\([^()]*\\))*\\))?");

    /** A Java source file of the application (main sources only). */
    record Source(String rel, String text, String code, String className) {
        int line(int offset) {
            int n = 1;
            for (int i = 0; i < offset && i < text.length(); i++) if (text.charAt(i) == '\n') n++;
            return n;
        }

        String lineText(int offset) {
            int from = text.lastIndexOf('\n', Math.max(0, offset - 1)) + 1;
            int to = text.indexOf('\n', offset);
            String l = text.substring(from, to < 0 ? text.length() : to).strip();
            return l.length() > 140 ? l.substring(0, 137) + "..." : l;
        }
    }

    /** An association field (or getter, property access) of an entity. */
    record Member(Source source, String kind, String args, String name, String type, String block, int offset,
                  boolean propertyAccess) {
        boolean jsonIgnored() { return JSON_IGNORED.matcher(block).find(); }
    }

    private final List<Source> sources = new ArrayList<>();
    private final Map<String, Source> entities = new LinkedHashMap<>();
    private final Map<String, List<Member>> associations = new LinkedHashMap<>();

    public EagerLint(Path root) {
        Path base = root.toAbsolutePath().normalize();
        try (Stream<Path> files = Files.walk(base)) {
            files.filter(p -> p.toString().endsWith(".java")).filter(Files::isRegularFile)
                    .filter(p -> !skipped(base, p)).sorted().forEach(p -> {
                        String text = read(p);
                        String name = p.getFileName().toString();
                        sources.add(new Source(base.relativize(p).toString(), text,
                                LazyAssociationFix.withoutComments(text), name.substring(0, name.length() - 5)));
                    });
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read the source tree " + root, e);
        }
        for (Source s : sources) {
            if (ENTITY.matcher(s.code()).find()) entities.put(s.className(), s);
        }
        for (Source s : entities.values()) associations.put(s.className(), members(s));
    }

    private static boolean skipped(Path base, Path p) {
        String rel = base.relativize(p).toString().replace('\\', '/');
        if (rel.contains("src/test/") || rel.startsWith("test/")) return true;
        for (Path part : base.relativize(p)) {
            if (SourceLocator.SKIPPED_DIRS.contains(part.toString())) return true;
        }
        return false;
    }

    private static String read(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public Set<String> entities() { return entities.keySet(); }

    List<Source> sources() { return sources; }

    /** The association members an entity (or mapped superclass, embeddable) declares. */
    List<Member> associations(String entity) { return associations.getOrDefault(entity, List.of()); }

    /** One finding per to-one association left EAGER, ordered by verdict (never read first), entity, field. */
    public List<Finding> run() {
        List<Finding> out = new ArrayList<>();
        for (List<Member> members : associations.values()) {
            for (Member m : members) {
                if (!m.kind().equals("ManyToOne") && !m.kind().equals("OneToOne")) continue;
                Matcher fetch = LazyAssociationFix.FETCH.matcher(m.args());
                boolean explicit = fetch.find();
                if (explicit && fetch.group(2).equals("LAZY")) continue;
                out.add(analyze(m, explicit));
            }
        }
        out.sort(Comparator.comparing(Finding::verdict).thenComparing(Finding::entity).thenComparing(Finding::field));
        return out;
    }

    private Finding analyze(Member m, boolean explicit) {
        Source owner = m.source();
        String field = m.name();
        String getter = "get" + Character.toUpperCase(field.charAt(0)) + field.substring(1);
        List<Site> reads = new ArrayList<>();
        Pattern call = Pattern.compile("(?:\\.|::)\\s*" + Pattern.quote(getter) + "\\b(?!\\s*\\{)");
        for (Source s : sources) {
            Matcher c = call.matcher(s.code());
            while (c.find()) reads.add(new Site(s.rel(), s.line(c.start()), s.lineText(c.start())));
        }
        // inside the entity: getPublisher() without a receiver, publisher.x / this.publisher.x
        Matcher bare = Pattern.compile("(?<![\\w$.])" + Pattern.quote(getter) + "\\s*\\(\\s*\\)(?!\\s*\\{|\\s*throws)")
                .matcher(owner.code());
        while (bare.find()) {
            if (!declaration(owner.code(), bare.start())) {
                reads.add(new Site(owner.rel(), owner.line(bare.start()), owner.lineText(bare.start())));
            }
        }
        Matcher nav = Pattern.compile("(?:(?<![\\w$.])|(?<=this\\.))" + Pattern.quote(field) + "\\s*\\.\\s*[A-Za-z_$]")
                .matcher(owner.code());
        while (nav.find()) {
            if (nav.start() >= m.offset() && nav.start() < m.offset() + m.block().length()) continue;
            reads.add(new Site(owner.rel(), owner.line(nav.start()), owner.lineText(nav.start())));
        }

        List<String> sameGetter = new ArrayList<>();
        Pattern declared = Pattern.compile("[\\w$>\\]]\\s+" + Pattern.quote(getter) + "\\s*\\([^)]*\\)\\s*(?:throws[^{;]*)?[{;]");
        for (Source s : sources) {
            if (s != owner && declared.matcher(s.code()).find()) sameGetter.add(s.className());
        }

        List<Site> undetermined = new ArrayList<>();
        if (!m.jsonIgnored()) undetermined.addAll(jackson(owner.className()));
        undetermined.addAll(reflectionMappers(owner.className()));
        undetermined.addAll(lombok(m));

        Verdict verdict = !reads.isEmpty() ? Verdict.READ
                : !undetermined.isEmpty() ? Verdict.UNDETERMINED : Verdict.NEVER_READ;
        return new Finding(owner.className(), field, "@" + m.kind(), explicit, m.args().contains("mappedBy"),
                m.type(), new Site(owner.rel(), owner.line(m.offset()), owner.lineText(m.offset())), verdict,
                dedupe(reads), dedupe(undetermined), sameGetter);
    }

    /** True when the name at {@code at} is a method declaration ({@code Publisher getPublisher()}). */
    private static boolean declaration(String code, int at) {
        int i = at - 1;
        while (i >= 0 && Character.isWhitespace(code.charAt(i))) i--;
        if (i < 0) return false;
        char c = code.charAt(i);
        if (c == '>' || c == ']') return true;
        if (!Character.isJavaIdentifierPart(c)) return false;
        int end = i + 1;
        while (i >= 0 && Character.isJavaIdentifierPart(code.charAt(i))) i--;
        String word = code.substring(i + 1, end);
        return !Set.of("return", "throw", "new", "else", "case", "yield", "assert").contains(word);
    }

    /** REST controller methods whose returned type serializes {@code owner}, directly or through associations. */
    private List<Site> jackson(String owner) {
        List<Site> out = new ArrayList<>();
        for (Source s : sources) {
            boolean restController = CONTROLLER.matcher(s.code()).find();
            Matcher mapping = MAPPING.matcher(s.code());
            while (mapping.find()) {
                int start = skipAnnotations(s.code(), mapping.end());
                int paren = s.code().indexOf('(', start);
                if (paren < 0 || Pattern.compile("[{};]|\\bclass\\b").matcher(s.code().substring(start, paren)).find()) {
                    continue; // a class-level mapping
                }
                String around = s.code().substring(Math.max(0, mapping.start() - 400), start);
                if (!restController && !around.contains("@ResponseBody")) continue;
                List<String> head = identifiers(s.code().substring(start, paren));
                if (head.size() < 2) continue;
                List<String> returned = head.subList(0, head.size() - 1).stream()
                        .filter(entities::containsKey).toList();
                for (String root : returned) {
                    List<String> path = path(root, owner, true);
                    if (path == null) continue;
                    String via = path.size() == 1 ? "" : ", through " + String.join(" -> ", path);
                    out.add(new Site(s.rel(), s.line(start), "returns " + root + " serialized by Jackson" + via
                            + ": " + s.lineText(start)));
                }
            }
        }
        return out;
    }

    /** Files using a reflection mapper and naming an entity that reaches {@code owner}. */
    private List<Site> reflectionMappers(String owner) {
        List<Site> out = new ArrayList<>();
        for (Source s : sources) {
            Matcher mapper = REFLECTION_MAPPER.matcher(s.code());
            if (!mapper.find()) continue;
            for (String e : entities.keySet()) {
                if (!Pattern.compile("\\b" + Pattern.quote(e) + "\\b").matcher(s.code()).find()) continue;
                List<String> path = path(e, owner, false);
                if (path == null) continue;
                String via = path.size() == 1 ? "" : " (reaches " + owner + " through " + String.join(" -> ", path) + ")";
                out.add(new Site(s.rel(), s.line(mapper.start()), "reflection mapper on " + e + via + ": "
                        + s.lineText(mapper.start())));
                break;
            }
        }
        return out;
    }

    /** Lombok {@code @Data} / {@code @ToString} / {@code @EqualsAndHashCode} on the entity including the field. */
    List<Site> lombok(Member m) {
        Source s = m.source();
        Matcher header = Pattern.compile("\\b(?:class|record)\\s+" + Pattern.quote(s.className()) + "\\b").matcher(s.code());
        if (!header.find()) return List.of();
        List<Site> out = new ArrayList<>();
        Matcher l = LOMBOK_CLASS.matcher(s.code()).region(0, header.start());
        while (l.find()) {
            String kind = l.group(1);
            String args = l.group(2) == null ? "" : l.group(2);
            boolean excluded = args.contains("\"" + m.name() + "\"") && args.contains("exclude")
                    || args.contains("onlyExplicitlyIncluded") && !m.block().matches("(?s).*@(?:lombok\\.)?"
                    + (kind.equals("EqualsAndHashCode") ? "EqualsAndHashCode" : "ToString") + "\\s*\\.\\s*Include.*");
            boolean fieldExcluded = switch (kind) {
                case "ToString" -> m.block().matches("(?s).*ToString\\s*\\.\\s*Exclude.*");
                case "EqualsAndHashCode" -> m.block().matches("(?s).*EqualsAndHashCode\\s*\\.\\s*Exclude.*");
                default -> m.block().matches("(?s).*ToString\\s*\\.\\s*Exclude.*")
                        && m.block().matches("(?s).*EqualsAndHashCode\\s*\\.\\s*Exclude.*");
            };
            if (excluded || fieldExcluded) continue;
            String what = kind.equals("Data") ? "toString / equals / hashCode" : kind.equals("ToString") ? "toString" : "equals / hashCode";
            out.add(new Site(s.rel(), s.line(l.start()), "Lombok @" + kind + " generates a " + what + " reading "
                    + m.name()));
        }
        return out;
    }

    /** Shortest path of entity names from {@code from} to {@code to} over the associations, or null. */
    List<String> path(String from, String to, boolean json) {
        Map<String, String> parent = new LinkedHashMap<>();
        Deque<String> queue = new ArrayDeque<>();
        parent.put(from, null);
        queue.add(from);
        while (!queue.isEmpty()) {
            String e = queue.poll();
            if (e.equals(to)) {
                List<String> path = new ArrayList<>();
                for (String x = e; x != null; x = parent.get(x)) path.add(0, x);
                return path;
            }
            for (Member m : associations.getOrDefault(e, List.of())) {
                if (json && (m.jsonIgnored() || jsonIgnoredByClass(m))) continue;
                for (String t : identifiers(m.type())) {
                    if (entities.containsKey(t) && !parent.containsKey(t)) {
                        parent.put(t, e);
                        queue.add(t);
                    }
                }
            }
        }
        return null;
    }

    static boolean jsonIgnoredByClass(Member m) {
        Matcher p = Pattern.compile("@(?:[\\w.]*\\.)?JsonIgnoreProperties\\s*\\(([^)]*)\\)").matcher(m.source().code());
        while (p.find()) if (p.group(1).contains("\"" + m.name() + "\"")) return true;
        return false;
    }

    /** The association members of an entity: field declarations, or getters for property access. */
    static List<Member> members(Source s) {
        String code = s.code();
        List<Member> out = new ArrayList<>();
        Matcher a = ASSOCIATION.matcher(code);
        while (a.find()) {
            int blockStart = Math.max(Math.max(code.lastIndexOf(';', a.start()), code.lastIndexOf('}', a.start())),
                    code.lastIndexOf('{', a.start())) + 1;
            int at = skipAnnotations(code, a.end());
            int end = at;
            while (end < code.length() && ";{=".indexOf(code.charAt(end)) < 0) end++;
            String decl = code.substring(at, end).strip();
            boolean method = decl.contains("(");
            List<String> ids = identifiers(method ? decl.substring(0, decl.indexOf('(')) : decl);
            ids.removeIf(MODIFIERS::contains);
            if (ids.size() < 2) continue;
            String name = ids.get(ids.size() - 1);
            if (method) {
                if (name.startsWith("get") && name.length() > 3) name = decap(name.substring(3));
                else if (name.startsWith("is") && name.length() > 2) name = decap(name.substring(2));
                else continue;
            }
            String head = method ? decl.substring(0, decl.indexOf('(')) : decl;
            String type = head.substring(0, head.lastIndexOf(ids.get(ids.size() - 1))).strip();
            for (String mod : MODIFIERS) type = type.replaceAll("\\b" + mod + "\\b", "");
            out.add(new Member(s, a.group(1), a.group(2) == null ? "" : a.group(2), name, type.strip(),
                    code.substring(blockStart, end), a.start(), method));
            a.region(end, code.length());
        }
        return out;
    }

    private static int skipAnnotations(String code, int from) {
        int i = from;
        while (true) {
            while (i < code.length() && Character.isWhitespace(code.charAt(i))) i++;
            Matcher m = ANNOTATION.matcher(code).region(i, code.length());
            if (i < code.length() && code.charAt(i) == '@' && m.lookingAt()) i = m.end();
            else return i;
        }
    }

    static List<String> identifiers(String s) {
        List<String> out = new ArrayList<>();
        Matcher m = IDENTIFIER.matcher(s);
        while (m.find()) out.add(m.group());
        return out;
    }

    private static String decap(String s) {
        return Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }

    private static List<Site> dedupe(List<Site> sites) {
        return List.copyOf(new LinkedHashSet<>(sites));
    }

    static String slug(String s) {
        return s.replaceAll("([a-z0-9])([A-Z])", "$1-$2").toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
    }
}
