package io.github.anthonydeseille.flairquery.analyzer.lint;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.SuperExpr;
import com.github.javaparser.ast.expr.TextBlockLiteralExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.expr.TypeExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithName;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.resolution.types.ResolvedType;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.JarTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.JavaParserTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import io.github.anthonydeseille.flairquery.analyzer.lint.EagerLint.Finding;
import io.github.anthonydeseille.flairquery.analyzer.lint.EagerLint.Member;
import io.github.anthonydeseille.flairquery.analyzer.lint.EagerLint.Site;
import io.github.anthonydeseille.flairquery.analyzer.lint.EagerLint.Source;
import io.github.anthonydeseille.flairquery.analyzer.lint.EagerLint.Verdict;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The EAGER associations seen from one endpoint: the calls are followed from the Spring controller method through
 * services, mappers and constructors down to the repositories, to know which entities the endpoint loads and which
 * of their associations it reads. {@link EagerLint} answers for the whole application, this one per endpoint.
 *
 * <p>The type a method is called on comes from JavaParser's symbol solver (JDK, application sources, and the
 * dependency jars when a classpath is given), then from the declared type of the variable; when neither knows, the
 * call is matched by name on the whole application: more calls are followed and more getters count as read, so a
 * wrong guess hides a useless EAGER, it does not invent one. Those matches are marked ({@code byName}).</p>
 *
 * <p>Not followed: events, aspects, interceptors, message listeners, calls made through reflection.</p>
 */
public final class EndpointLint {

    /** An entity loaded by the endpoint: where, and by what (repository method, association). */
    public record Load(String entity, Site site, String via) { }

    /** A place reading an association; {@code byName}: the receiver's type is unknown. */
    public record Read(Site site, boolean byName) { }

    /** One EAGER association of an entity the endpoint loads, as this endpoint uses it. */
    public record Use(Finding association, Verdict verdict, Load load, List<Read> reads, List<Site> undetermined) { }

    public record Report(String endpoint, Site controller, List<Load> loads, List<Use> uses) { }

    private record Endpoint(String name, MethodDeclaration method) { }

    /** What the walk from one controller method found. */
    private static final class Walk {
        final Set<Node> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        final Deque<CallableDeclaration<?>> queue = new ArrayDeque<>();
        final Map<String, Load> roots = new LinkedHashMap<>();
        /** "Book.publisher" or, receiver unknown, "?.publisher". */
        final Map<String, Set<Read>> reads = new LinkedHashMap<>();
        /** Fields named by a JOIN FETCH or an @EntityGraph of a reached query. */
        final Set<String> fetched = new LinkedHashSet<>();
        /** Reflection mapper reached -> entities it is given (empty: unknown). */
        final Map<Site, Set<String>> mappers = new LinkedHashMap<>();

        void follow(CallableDeclaration<?> c) {
            if (visited.add(c)) queue.add(c);
        }
    }

    private static final Map<String, String> VERBS = Map.of("GetMapping", "GET", "PostMapping", "POST",
            "PutMapping", "PUT", "DeleteMapping", "DELETE", "PatchMapping", "PATCH", "RequestMapping", "ANY");
    private static final Set<String> JSON_CALLS = Set.of("convertValue", "valueToTree", "writeValueAsString",
            "writeValueAsBytes", "copyProperties");
    private static final Set<String> MAPPER_TYPES = Set.of("ModelMapper", "DozerBeanMapper");
    private static final Set<String> ENTITY_MANAGERS = Set.of("EntityManager", "Session", "StatelessSession");
    private static final Pattern INHERITED_LOAD = Pattern.compile("(?:find|get|read|query|stream)\\w*|deleteById");
    /** Collection, Stream, Optional, Page methods keeping the element type; those returning one element; those
     *  whose lambda receives one. */
    private static final Set<String> SAME_ELEMENT = Set.of("stream", "parallelStream", "filter", "sorted", "limit", "skip",
            "distinct", "peek", "toList", "findFirst", "findAny", "min", "max", "or", "getContent", "reversed", "subList",
            "takeWhile", "dropWhile", "sequential", "parallel");
    private static final Set<String> ONE_ELEMENT = Set.of("get", "orElse", "orElseGet", "orElseThrow", "getFirst", "getLast");
    private static final Set<String> ELEMENT_LAMBDA = Set.of("filter", "map", "flatMap", "forEach", "forEachOrdered", "peek",
            "anyMatch", "allMatch", "noneMatch", "ifPresent", "ifPresentOrElse", "mapToInt", "mapToLong", "mapToDouble",
            "mapToObj", "removeIf", "takeWhile", "dropWhile", "mapMulti");
    private static final Set<String> CONTAINERS = Set.of("List", "Set", "Collection", "Iterable", "Stream", "Optional", "Page",
            "Slice", "ArrayList", "HashSet", "LinkedHashSet", "SortedSet", "Queue", "Deque", "SequencedCollection");
    private static final Pattern JOIN_FETCH = Pattern.compile("(?i)\\bjoin\\s+fetch\\s+\\w+\\.(\\w+)");

    private final EagerLint lint;
    private final List<Finding> eager;
    /** By simple name; an entity wins over another class of the same name. */
    private final Map<String, TypeDeclaration<?>> types = new LinkedHashMap<>();
    /** Every application type of a simple name: a call is followed in all of them. */
    private final Map<String, List<TypeDeclaration<?>>> homonyms = new HashMap<>();
    /** Simple name of a supertype -> application types extending / implementing it. */
    private final Map<String, List<TypeDeclaration<?>>> subtypes = new HashMap<>();
    private final Map<CompilationUnit, Source> sourceOf = new IdentityHashMap<>();
    private final List<Endpoint> endpoints = new ArrayList<>();
    private final List<String> unparsed = new ArrayList<>();

    /** @param jars dependency jars of the application (may be empty: declared types and names are used instead) */
    public EndpointLint(Path root, Collection<Path> jars) throws IOException {
        lint = new EagerLint(root);
        Path base = root.toAbsolutePath().normalize();

        CombinedTypeSolver solver = new CombinedTypeSolver(new ReflectionTypeSolver());
        ParserConfiguration config = new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)
                .setSymbolResolver(new JavaSymbolSolver(solver));
        Set<Path> sourceRoots = new LinkedHashSet<>();
        JavaParser parser = new JavaParser(config);
        for (Source s : lint.sources()) {
            ParseResult<CompilationUnit> r = parser.parse(s.text());
            if (!r.isSuccessful() || r.getResult().isEmpty()) {
                unparsed.add(s.rel());
                continue;
            }
            CompilationUnit cu = r.getResult().get();
            sourceOf.put(cu, s);
            sourceRoot(base.resolve(s.rel()), cu).ifPresent(sourceRoots::add);
            for (TypeDeclaration<?> t : cu.findAll(TypeDeclaration.class)) {
                String name = t.getNameAsString();
                homonyms.computeIfAbsent(name, k -> new ArrayList<>()).add(t);
                boolean entity = t.isTopLevelType() && s.className().equals(name) && lint.entities().contains(name);
                if (entity) types.put(name, t);
                else types.putIfAbsent(name, t);
            }
        }
        for (Path p : sourceRoots) {
            solver.add(new JavaParserTypeSolver(p, new ParserConfiguration()
                    .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)));
        }
        for (Path jar : jars) {
            if (jar.toString().endsWith(".jar") && Files.isRegularFile(jar)) solver.add(new JarTypeSolver(jar));
        }
        for (TypeDeclaration<?> t : allTypes()) {
            for (ClassOrInterfaceType s : supertypes(t)) {
                subtypes.computeIfAbsent(s.getNameAsString(), k -> new ArrayList<>()).add(t);
            }
        }
        for (TypeDeclaration<?> t : allTypes()) endpoints.addAll(endpoints(t));
        eager = typed(lint.run());
    }

    private List<TypeDeclaration<?>> allTypes() {
        List<TypeDeclaration<?>> out = new ArrayList<>();
        homonyms.values().forEach(out::addAll);
        out.sort(java.util.Comparator.comparing(x -> sourceOf.get(x.findCompilationUnit().orElseThrow()).rel()));
        return out;
    }

    /** {@link EagerLint#run()} for the whole application, without the calls known to be on another class. */
    public List<Finding> application() { return eager; }

    Set<String> entities() { return lint.entities(); }

    /**
     * Drops the reads whose receiver is known not to be the entity ({@code path.getParent()} for
     * {@code Section.parent}); a receiver of unknown type still counts as a read.
     */
    private List<Finding> typed(List<Finding> findings) {
        List<Finding> out = new ArrayList<>();
        for (Finding f : findings) {
            Set<String> foreign = new LinkedHashSet<>();
            Set<String> kept = new LinkedHashSet<>();
            boolean ambiguous = false;
            for (Map.Entry<CompilationUnit, Source> e : sourceOf.entrySet()) {
                if (!e.getValue().code().contains(f.getter())) continue;
                List<Node> calls = new ArrayList<>(e.getKey().findAll(MethodCallExpr.class,
                        c -> c.getNameAsString().equals(f.getter()) && c.getScope().isPresent()));
                calls.addAll(e.getKey().findAll(MethodReferenceExpr.class, r -> r.getIdentifier().equals(f.getter())));
                for (Node c : calls) {
                    Expression scope = c instanceof MethodCallExpr x ? x.getScope().get() : ((MethodReferenceExpr) c).getScope();
                    Optional<String> receiver = typeOf(scope, 0);
                    boolean other = receiver.isPresent() && !mayBe(receiver.get(), f.entity());
                    ambiguous |= receiver.isEmpty();
                    // the text match is on the line of the dot, the call's name may be on the next one
                    int from = scope.getEnd().map(p -> p.line).orElse(0);
                    for (int l = from; l <= site(c).line(); l++) (other ? foreign : kept).add(e.getValue().rel() + ":" + l);
                }
            }
            foreign.removeAll(kept);
            List<Site> reads = f.reads().stream().filter(s -> !foreign.contains(s.file() + ":" + s.line())).toList();
            Verdict v = !reads.isEmpty() ? Verdict.READ : !f.undetermined().isEmpty() ? Verdict.UNDETERMINED : Verdict.NEVER_READ;
            out.add(new Finding(f.entity(), f.field(), f.annotation(), f.explicit(), f.inverse(), f.target(),
                    f.declaration(), v, reads, f.undetermined(), ambiguous ? f.sameGetter() : List.of()));
        }
        out.sort(java.util.Comparator.comparing(Finding::verdict).thenComparing(Finding::entity).thenComparing(Finding::field));
        return List.copyOf(out);
    }

    /** Whether a value declared as {@code type} can be an {@code entity}: itself, a subclass, a supertype. */
    private boolean mayBe(String type, String entity) {
        return type.equals(entity) || owners(type).contains(entity) || inherits(entity, type, 0) || inherits(type, entity, 0);
    }

    private boolean inherits(String type, String ancestor, int depth) {
        TypeDeclaration<?> t = types.get(type);
        return t != null && depth < 10 && supertypes(t).stream().map(ClassOrInterfaceType::getNameAsString)
                .anyMatch(s -> s.equals(ancestor) || inherits(s, ancestor, depth + 1));
    }

    /** Files JavaParser could not parse: their calls are not followed. */
    public List<String> unparsed() { return List.copyOf(unparsed); }

    /** The report of every endpoint, in the order of the sources. */
    public List<Report> run() {
        return endpoints.stream().map(this::report).toList();
    }

    /**
     * The endpoint names a request designates: the exact name first ({@code GET /books/{id}}), else the templates a
     * concrete path matches ({@code GET /books/42}); the verb may be omitted.
     */
    public static List<String> matching(Collection<String> names, String wanted) {
        String w = wanted.strip();
        int q = w.indexOf('?');
        if (q >= 0) w = w.substring(0, q);
        int space = w.indexOf(' ');
        String verb = space < 0 ? null : w.substring(0, space).toUpperCase(Locale.ROOT);
        String path = normalize(space < 0 ? w : w.substring(space + 1));
        List<String> exact = new ArrayList<>();
        List<String> template = new ArrayList<>();
        for (String n : new LinkedHashSet<>(names)) {
            String v = n.substring(0, n.indexOf(' '));
            String p = n.substring(n.indexOf(' ') + 1);
            if (verb != null && !v.equals("ANY") && !v.equals(verb)) continue;
            if (p.equals(path)) exact.add(n);
            StringBuilder regex = new StringBuilder();
            Matcher var = Pattern.compile("\\{[^/]+}").matcher(p);
            int from = 0;
            while (var.find()) {
                regex.append(Pattern.quote(p.substring(from, var.start()))).append("[^/]+");
                from = var.end();
            }
            if (path.matches(regex.append(Pattern.quote(p.substring(from))).toString())) template.add(n);
        }
        return exact.isEmpty() ? template : exact;
    }

    // ------------------------------------------------------------------ endpoints

    private List<Endpoint> endpoints(TypeDeclaration<?> t) {
        if (annotation(t, "FeignClient").isPresent()) return List.of();
        List<String> prefixes = annotation(t, "RequestMapping").map(this::paths).orElse(List.of(""));
        List<Endpoint> out = new ArrayList<>();
        for (MethodDeclaration m : t.getMethods()) {
            for (AnnotationExpr a : m.getAnnotations()) {
                String verb = VERBS.get(a.getName().getIdentifier());
                if (verb == null) continue;
                Matcher rm = Pattern.compile("RequestMethod\\s*\\.\\s*(\\w+)|\\bmethod\\s*=\\s*\\{?\\s*([A-Z]+)\\b").matcher(a.toString());
                if (verb.equals("ANY") && rm.find()) verb = rm.group(1) != null ? rm.group(1) : rm.group(2);
                for (String prefix : prefixes) {
                    for (String p : paths(a)) out.add(new Endpoint(verb + " " + normalize(prefix + "/" + p), m));
                }
            }
        }
        return out;
    }

    private List<String> paths(AnnotationExpr a) {
        Expression value = null;
        if (a.isSingleMemberAnnotationExpr()) value = a.asSingleMemberAnnotationExpr().getMemberValue();
        if (a.isNormalAnnotationExpr()) {
            value = a.asNormalAnnotationExpr().getPairs().stream()
                    .filter(p -> p.getNameAsString().equals("value") || p.getNameAsString().equals("path"))
                    .map(p -> p.getValue()).findFirst().orElse(null);
        }
        if (value == null) return List.of("");
        List<String> out = new ArrayList<>();
        if (value instanceof ArrayInitializerExpr array) array.getValues().forEach(v -> out.add(string(v, 0)));
        else out.add(string(value, 0));
        return out.isEmpty() ? List.of("") : out;
    }

    /** A constant string expression: literal, concatenation, constant of an application class. */
    private String string(Expression e, int depth) {
        if (e instanceof StringLiteralExpr s) return s.asString();
        if (e instanceof TextBlockLiteralExpr s) return s.asString();
        if (e instanceof EnclosedExpr s) return string(s.getInner(), depth);
        if (e instanceof BinaryExpr b) return string(b.getLeft(), depth) + string(b.getRight(), depth);
        String name = e instanceof NameExpr n ? n.getNameAsString() : e instanceof FieldAccessExpr f ? f.getNameAsString() : null;
        if (name != null && depth < 5) {
            TypeDeclaration<?> in = e instanceof FieldAccessExpr f
                    ? types.get(f.getScope().toString().replaceAll(".*\\.", "")) : enclosing(e);
            Optional<Expression> init = in == null ? Optional.empty() : in.getFieldByName(name)
                    .flatMap(f -> f.getVariables().stream().filter(v -> v.getNameAsString().equals(name)).findFirst())
                    .flatMap(VariableDeclarator::getInitializer);
            if (init.isPresent()) return string(init.get(), depth + 1);
        }
        return "{" + e + "}";
    }

    private static String normalize(String path) {
        String p = ("/" + path).replaceAll("/+", "/");
        return p.length() > 1 && p.endsWith("/") ? p.substring(0, p.length() - 1) : p;
    }

    // ------------------------------------------------------------------ one endpoint

    private Report report(Endpoint e) {
        Walk w = new Walk();
        w.follow(e.method());
        // mappings declared on an interface: the controller implementing it
        overrides(e.method()).forEach(w::follow);
        while (!w.queue.isEmpty()) visit(w.queue.poll(), w);

        Set<String> serialized = new LinkedHashSet<>();
        if (rest(e.method())) serialized.addAll(entitiesIn(e.method().getType()));
        Map<String, Load> loaded = loaded(w, serialized);

        List<Use> uses = new ArrayList<>();
        for (Finding f : eager) {
            Load load = null;
            for (Map.Entry<String, Load> l : loaded.entrySet()) {
                if (owners(l.getKey()).contains(f.entity())) { load = l.getValue(); break; }
            }
            if (load == null) continue;
            uses.add(use(e, f, load, w, serialized));
        }
        return new Report(e.name(), site(e.method()), List.copyOf(loaded.values()), uses);
    }

    private Use use(Endpoint e, Finding f, Load load, Walk w, Set<String> serialized) {
        List<Read> reads = reads(w, f.entity(), f.field());
        Set<Site> undetermined = new LinkedHashSet<>();
        Member member = lint.associations(f.entity()).stream().filter(m -> m.name().equals(f.field())).findFirst().orElseThrow();
        if (!member.jsonIgnored() && !EagerLint.jsonIgnoredByClass(member)) {
            for (String root : serialized) {
                List<String> path = lint.path(root, f.entity(), true);
                if (path == null) continue;
                Site s = site(e.method());
                undetermined.add(new Site(s.file(), s.line(), "returns " + root + " serialized by Jackson"
                        + (path.size() == 1 ? "" : ", through " + String.join(" -> ", path))));
            }
        }
        w.mappers.forEach((s, given) -> {
            if (given.isEmpty() || given.stream().anyMatch(g -> lint.path(g, f.entity(), false) != null)) {
                undetermined.add(new Site(s.file(), s.line(), "reflection mapper: " + s.detail()));
            }
        });
        undetermined.addAll(lint.lombok(member));
        Verdict v = !reads.isEmpty() ? Verdict.READ : !undetermined.isEmpty() ? Verdict.UNDETERMINED : Verdict.NEVER_READ;
        return new Use(f, v, load, reads, List.copyOf(undetermined));
    }

    private static List<Read> reads(Walk w, String entity, String field) {
        Set<Read> out = new LinkedHashSet<>(w.reads.getOrDefault(entity + "." + field, Set.of()));
        out.addAll(w.reads.getOrDefault("?." + field, Set.of()));
        return List.copyOf(out);
    }

    /** Entities loaded by the queries reached, then through EAGER, read, fetched or serialized associations. */
    private Map<String, Load> loaded(Walk w, Set<String> serialized) {
        Map<String, Load> out = new LinkedHashMap<>();
        Deque<Load> queue = new ArrayDeque<>(w.roots.values());
        while (!queue.isEmpty()) {
            Load l = queue.poll();
            if (out.putIfAbsent(l.entity(), l) != null) continue;
            for (TypeDeclaration<?> sub : subtypes.getOrDefault(l.entity(), List.of())) {
                if (lint.entities().contains(sub.getNameAsString())) {
                    queue.add(new Load(sub.getNameAsString(), l.site(), "subclass of " + l.entity()));
                }
            }
            for (String owner : owners(l.entity())) {
                for (Member m : lint.associations(owner)) {
                    String name = owner + "." + m.name();
                    boolean isEager = eager.stream().anyMatch(f -> f.association().equals(name)) || m.args().contains("EAGER");
                    boolean json = serialized.stream().anyMatch(s -> lint.path(s, owner, true) != null)
                            && !m.jsonIgnored() && !EagerLint.jsonIgnoredByClass(m);
                    String via = isEager ? name + ", EAGER" : !reads(w, owner, m.name()).isEmpty() ? name + ", read"
                            : w.fetched.contains(m.name()) ? name + ", fetched by the query"
                            : json ? name + ", serialized by Jackson" : null;
                    if (via == null) continue;
                    for (String target : EagerLint.identifiers(m.type())) {
                        if (lint.entities().contains(target)) queue.add(new Load(target, l.site(), via));
                    }
                }
            }
        }
        return out;
    }

    /** The classes whose mapped fields an entity has: itself, its mapped superclasses, its embeddables. */
    private Set<String> owners(String entity) {
        Set<String> out = new LinkedHashSet<>();
        Deque<String> queue = new ArrayDeque<>(List.of(entity));
        while (!queue.isEmpty()) {
            String n = queue.poll();
            TypeDeclaration<?> t = types.get(n);
            if (!lint.entities().contains(n) || !out.add(n) || t == null) continue;
            supertypes(t).forEach(s -> queue.add(s.getNameAsString()));
            for (FieldDeclaration f : t.getFields()) {
                TypeDeclaration<?> ft = types.get(simple(f.getCommonType()));
                if (ft != null && annotation(ft, "Embeddable").isPresent()) queue.add(ft.getNameAsString());
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ the walk

    private void visit(CallableDeclaration<?> c, Walk w) {
        TypeDeclaration<?> type = enclosing(c);
        if (type != null && lint.entities().contains(type.getNameAsString())) ownFields(c, type.getNameAsString(), w);
        for (MethodCallExpr call : c.findAll(MethodCallExpr.class)) {
            call(call.getNameAsString(), call.getArguments(), call.getScope().orElse(null), call, w);
        }
        for (MethodReferenceExpr ref : c.findAll(MethodReferenceExpr.class)) {
            if (ref.getIdentifier().equals("new")) construct(ref.getScope().toString(), -1, w);
            else call(ref.getIdentifier(), null, ref.getScope(), ref, w);
        }
        for (ObjectCreationExpr n : c.findAll(ObjectCreationExpr.class)) {
            construct(n.getType().getNameAsString(), n.getArguments().size(), w);
        }
    }

    /** Associations an entity's own method reads through the field; its plain getter is counted at the call. */
    private void ownFields(CallableDeclaration<?> c, String entity, Walk w) {
        for (Member m : lint.associations(entity)) {
            if (c.getNameAsString().equals(getter(m.name()))) continue;
            List<Node> uses = new ArrayList<>();
            boolean shadowed = c.getParameters().stream().anyMatch(p -> p.getNameAsString().equals(m.name()));
            if (!shadowed) uses.addAll(c.findAll(NameExpr.class, n -> n.getNameAsString().equals(m.name())));
            uses.addAll(c.findAll(FieldAccessExpr.class, f -> f.getNameAsString().equals(m.name()) && f.getScope() instanceof ThisExpr));
            for (Node n : uses) {
                boolean written = n.getParentNode().filter(p -> p instanceof AssignExpr a && a.getTarget() == n).isPresent();
                if (!written) read(w, entity + "." + m.name(), n, false);
            }
        }
    }

    private void construct(String type, int arity, Walk w) {
        homonyms.getOrDefault(type.replaceAll("<.*", "").replaceAll(".*\\.", ""), List.of()).forEach(t -> construct(t, arity, w));
    }

    private void construct(TypeDeclaration<?> t, int arity, Walk w) {
        for (ConstructorDeclaration k : t.getConstructors()) if (accepts(k, arity)) w.follow(k);
        if (t instanceof RecordDeclaration r) {
            r.getCompactConstructors().forEach(k -> k.findAll(MethodCallExpr.class)
                    .forEach(m -> call(m.getNameAsString(), m.getArguments(), m.getScope().orElse(null), m, w)));
        }
    }

    /** @param args null for a method reference (arity unknown) */
    private void call(String name, List<Expression> args, Expression scope, Node at, Walk w) {
        int arity = args == null ? -1 : args.size();
        Optional<String> receiver = scope == null ? Optional.empty() : typeOf(scope, 0);

        if (JSON_CALLS.contains(name) || receiver.filter(MAPPER_TYPES::contains).isPresent()) {
            mapper(args, at, w);
            return;
        }
        if (scope == null) {
            for (TypeDeclaration<?> t = enclosing(at); t != null; t = t.getParentNode().map(EndpointLint::enclosing).orElse(null)) {
                if (dispatch(t, name, arity, args, at, w)) return;
            }
            // a static import
            at.findCompilationUnit().stream().flatMap(cu -> cu.getImports().stream()).filter(i -> i.isStatic()).forEach(i -> {
                String full = i.getNameAsString();
                String owner = i.isAsterisk() ? full : full.replaceAll("\\.[^.]*$", "");
                if (!i.isAsterisk() && !full.endsWith("." + name)) return;
                TypeDeclaration<?> t = types.get(owner.replaceAll(".*\\.", ""));
                if (t != null) dispatch(t, name, arity, args, at, w);
            });
            return;
        }
        if (receiver.isPresent()) {
            List<TypeDeclaration<?>> named = homonyms.getOrDefault(receiver.get(), List.of());
            if (!named.isEmpty()) {
                named.forEach(t -> dispatch(t, name, arity, args, at, w));
            } else if (ENTITY_MANAGERS.contains(receiver.get()) && args != null) {
                for (Expression a : args) {
                    if (a instanceof ClassExpr k && lint.entities().contains(simple(k.getType()))) {
                        load(w, simple(k.getType()), at, receiver.get() + "." + name);
                    }
                    a.findAll(StringLiteralExpr.class).forEach(s -> fetched(s.asString(), w));
                    a.findAll(TextBlockLiteralExpr.class).forEach(s -> fetched(s.asString(), w));
                }
            }
            return;
        }
        // receiver unknown: by name in the whole application
        property(name, arity).ifPresent(p -> {
            if (associationNamed(p)) read(w, "?." + p, at, true);
        });
        for (TypeDeclaration<?> t : allTypes()) {
            if (controller(t)) continue;
            for (MethodDeclaration m : t.getMethodsByName(name)) {
                if (!accepts(m, arity)) continue;
                if (repositoryEntity(t).isPresent()) query(t, m, at, w);
                else w.follow(m);
            }
        }
    }

    /** A call on a known application type; false when neither it nor its supertypes know the method. */
    private boolean dispatch(TypeDeclaration<?> t, String name, int arity, List<Expression> args, Node at, Walk w) {
        boolean known = false;
        Optional<String> property = property(name, arity);
        if (property.isPresent()) {
            for (String owner : owners(t.getNameAsString())) {
                if (lint.associations(owner).stream().anyMatch(m -> m.name().equals(property.get()))) {
                    read(w, owner + "." + property.get(), at, false);
                    known = true;
                }
            }
            // an interface an entity may implement
            if (!known && t instanceof ClassOrInterfaceDeclaration c && c.isInterface() && associationNamed(property.get())
                    && subtypes.getOrDefault(t.getNameAsString(), List.of()).stream()
                    .anyMatch(s -> lint.entities().contains(s.getNameAsString()))) {
                read(w, "?." + property.get(), at, true);
            }
        }
        List<MethodDeclaration> found = lookup(t, name, arity);
        Optional<String> entity = repositoryEntity(t);
        for (MethodDeclaration m : found) {
            known = true;
            TypeDeclaration<?> declaring = enclosing(m);
            if (entity.isPresent() && m.getBody().isEmpty() && repositoryEntity(declaring).isPresent()) {
                query(t, m, at, w);
                continue;
            }
            if (m.getBody().isEmpty() && annotation(declaring, "Mapper").isPresent()) {      // MapStruct
                Set<String> given = new LinkedHashSet<>();
                m.getParameters().forEach(p -> given.addAll(entitiesIn(p.getType())));
                if (!given.isEmpty()) w.mappers.put(site(at), given);
            }
            w.follow(m);
            overrides(m).forEach(w::follow);
        }
        if (entity.isPresent() && found.isEmpty() && INHERITED_LOAD.matcher(name).matches()) {
            load(w, entity.get(), at, t.getNameAsString() + "." + name);
            known = true;
        }
        return known;
    }

    /** A query method declared by a repository: the entities it returns (none for a DTO projection). */
    private void query(TypeDeclaration<?> repository, MethodDeclaration m, Node at, Walk w) {
        Set<String> returned = entitiesIn(m.getType());
        boolean generic = m.getTypeParameters().stream().anyMatch(p ->
                EagerLint.identifiers(m.getType().toString()).contains(p.getNameAsString()));
        if (returned.isEmpty() && !generic) return;
        if (returned.isEmpty()) repositoryEntity(repository).ifPresent(returned::add);
        for (String e : returned) load(w, e, at, repository.getNameAsString() + "." + m.getNameAsString());
        annotation(m, "Query").ifPresent(q -> {
            StringBuilder text = new StringBuilder();
            q.findAll(StringLiteralExpr.class).forEach(s -> text.append(s.asString()));
            q.findAll(TextBlockLiteralExpr.class).forEach(s -> text.append(s.asString()));
            fetched(text.toString(), w);
        });
        annotation(m, "EntityGraph").ifPresent(g -> g.findAll(StringLiteralExpr.class)
                .forEach(s -> w.fetched.addAll(List.of(s.asString().split("\\.")))));
    }

    private static void fetched(String jpql, Walk w) {
        Matcher m = JOIN_FETCH.matcher(jpql);
        while (m.find()) w.fetched.add(m.group(1));
    }

    private void mapper(List<Expression> args, Node at, Walk w) {
        Set<String> given = new LinkedHashSet<>();
        if (args != null && !args.isEmpty()) {
            Optional<String> type = typeOf(args.get(0), 0);
            if (type.isPresent() && types.containsKey(type.get())) {
                if (!lint.entities().contains(type.get())) return;       // a DTO
                given.add(type.get());
            }
        }
        w.mappers.put(site(at), given);
    }

    private void load(Walk w, String entity, Node at, String via) {
        w.roots.putIfAbsent(entity, new Load(entity, site(at), via));
    }

    private void read(Walk w, String key, Node at, boolean byName) {
        w.reads.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(new Read(site(at), byName));
    }

    // ------------------------------------------------------------------ types

    /** Simple name of an expression's class; empty when unknown. */
    private Optional<String> typeOf(Expression e, int depth) {
        if (depth > 20) return Optional.empty();
        if (e instanceof EnclosedExpr p) return typeOf(p.getInner(), depth + 1);
        if (e instanceof ThisExpr || e instanceof SuperExpr) {
            return Optional.ofNullable(enclosing(e)).map(TypeDeclaration::getNameAsString);
        }
        if (e instanceof TypeExpr t) return Optional.of(simple(t.getType()));
        if (e instanceof ObjectCreationExpr n) return Optional.of(n.getType().getNameAsString());
        if (e.isLiteralExpr()) return Optional.of("String");
        try {
            ResolvedType r = e.calculateResolvedType();
            // a lambda parameter: Optional<Section>.filter gives ? super Section
            if (r.isWildcard() && r.asWildcard().isBounded()) r = r.asWildcard().getBoundedType();
            if (r.isReferenceType()) {
                String n = r.asReferenceType().getQualifiedName();
                if (!n.equals("java.lang.Object")) return Optional.of(n.substring(n.lastIndexOf('.') + 1));
            }
        } catch (RuntimeException | StackOverflowError | NoClassDefFoundError unresolved) {
            // a type outside the given classpath: declared types below
        }
        if (e instanceof NameExpr n) {
            Optional<Type> declared = declaredType(n);
            if (declared.isPresent()) {
                Optional<String> k = known(declared.get());
                if (k.isPresent()) return k;
                Optional<Expression> init = declared.get().isVarType() ? declared.get().getParentNode()
                        .filter(VariableDeclarator.class::isInstance).flatMap(v -> ((VariableDeclarator) v).getInitializer())
                        : Optional.empty();
                return init.isPresent() ? typeOf(init.get(), depth + 1) : lambdaElement(n, depth);
            }
            boolean variable = Character.isLowerCase(n.getNameAsString().charAt(0));
            return variable ? Optional.empty() : Optional.of(n.getNameAsString());       // a class: static call
        }
        if (e instanceof FieldAccessExpr f) {
            if (Character.isUpperCase(f.getNameAsString().charAt(0))) return Optional.of(f.getNameAsString());
            TypeDeclaration<?> t = typeOf(f.getScope(), depth + 1).<TypeDeclaration<?>>map(types::get).orElse(null);
            return t == null ? Optional.empty() : t.getFieldByName(f.getNameAsString()).flatMap(x -> known(x.getCommonType()));
        }
        if (e instanceof MethodCallExpr m) {
            TypeDeclaration<?> t = m.getScope().isEmpty() ? enclosing(m)
                    : typeOf(m.getScope().get(), depth + 1).<TypeDeclaration<?>>map(types::get).orElse(null);
            if (t == null || lookup(t, m.getNameAsString(), m.getArguments().size()).isEmpty()) {
                return m.getScope().isPresent() && ONE_ELEMENT.contains(m.getNameAsString())
                        ? element(m.getScope().get(), depth + 1) : Optional.empty();
            }
            return lookup(t, m.getNameAsString(), m.getArguments().size()).stream().findFirst().flatMap(x -> known(x.getType()));
        }
        return Optional.empty();
    }

    /** The type of an untyped lambda parameter: the element of what the lambda is applied to. */
    private Optional<String> lambdaElement(NameExpr n, int depth) {
        for (Node p = n; p != null; p = p.getParentNode().orElse(null)) {
            if (!(p instanceof com.github.javaparser.ast.expr.LambdaExpr l)
                    || l.getParameters().stream().noneMatch(x -> x.getNameAsString().equals(n.getNameAsString()))) continue;
            return l.getParameters().size() == 1 && l.getParentNode().orElse(null) instanceof MethodCallExpr m
                    && m.getScope().isPresent() && ELEMENT_LAMBDA.contains(m.getNameAsString())
                    ? element(m.getScope().get(), depth + 1) : Optional.empty();
        }
        return Optional.empty();
    }

    /** Element type of a collection, stream, optional or page expression; empty when unknown. */
    private Optional<String> element(Expression e, int depth) {
        if (depth > 20) return Optional.empty();
        if (e instanceof EnclosedExpr p) return element(p.getInner(), depth + 1);
        if (e instanceof NameExpr n) {
            Optional<Type> declared = declaredType(n);
            if (declared.isPresent() && declared.get().isVarType()) {
                return declared.get().getParentNode().filter(VariableDeclarator.class::isInstance)
                        .flatMap(v -> ((VariableDeclarator) v).getInitializer()).flatMap(i -> element(i, depth + 1));
            }
            return declared.flatMap(EndpointLint::elementOf);
        }
        if (!(e instanceof MethodCallExpr m)) return Optional.empty();
        TypeDeclaration<?> t = m.getScope().isEmpty() ? enclosing(m)
                : typeOf(m.getScope().get(), depth + 1).<TypeDeclaration<?>>map(types::get).orElse(null);
        if (t != null) {
            List<MethodDeclaration> found = lookup(t, m.getNameAsString(), m.getArguments().size());
            if (!found.isEmpty()) return elementOf(found.get(0).getType());
            return INHERITED_LOAD.matcher(m.getNameAsString()).matches() ? repositoryEntity(t) : Optional.empty();
        }
        return m.getScope().isPresent() && SAME_ELEMENT.contains(m.getNameAsString())
                ? element(m.getScope().get(), depth + 1) : Optional.empty();
    }

    private static Optional<String> elementOf(Type t) {
        if (!(t instanceof ClassOrInterfaceType c) || !CONTAINERS.contains(c.getNameAsString())) return Optional.empty();
        return c.getTypeArguments().filter(a -> a.size() == 1).flatMap(a -> known(a.get(0)));
    }

    /** Declared type of a variable: the closest local, parameter or field of that name. */
    private static Optional<Type> declaredType(NameExpr n) {
        String name = n.getNameAsString();
        for (Node p = n; p != null; p = p.getParentNode().orElse(null)) {
            if (p instanceof com.github.javaparser.ast.expr.LambdaExpr l) {
                for (Parameter x : l.getParameters()) if (x.getNameAsString().equals(name)) return Optional.of(x.getType());
            }
            if (p instanceof CallableDeclaration<?> c) {
                List<Type> locals = c.findAll(VariableDeclarator.class, v -> v.getNameAsString().equals(name)).stream()
                        .map(VariableDeclarator::getType).distinct().toList();
                if (locals.size() == 1) return Optional.of(locals.get(0));
                if (locals.size() > 1) return Optional.of(new com.github.javaparser.ast.type.UnknownType());
                for (Parameter x : c.getParameters()) if (x.getNameAsString().equals(name)) return Optional.of(x.getType());
            }
            if (p instanceof RecordDeclaration r) {
                for (Parameter x : r.getParameters()) if (x.getNameAsString().equals(name)) return Optional.of(x.getType());
            }
            if (p instanceof TypeDeclaration<?> t) {
                Optional<Type> f = t.getFieldByName(name).map(FieldDeclaration::getCommonType);
                if (f.isPresent()) return f;
            }
        }
        return Optional.empty();
    }

    /** Empty for what names no class: {@code var}, an untyped lambda parameter, a type variable. */
    private static Optional<String> known(Type t) {
        if (t.isVarType() || t.isUnknownType()) return Optional.empty();
        String n = simple(t);
        return t.isWildcardType() || n.matches("[A-Z][A-Z0-9]?") || n.equals("Object") ? Optional.empty() : Optional.of(n);
    }

    private static String simple(Type t) {
        return t instanceof ClassOrInterfaceType c ? c.getNameAsString() : t.asString();
    }

    private Set<String> entitiesIn(Type t) {
        Set<String> out = new LinkedHashSet<>(EagerLint.identifiers(t.toString()));
        out.retainAll(lint.entities());
        return out;
    }

    /** Methods of that name in the type, else in its application supertypes. */
    private List<MethodDeclaration> lookup(TypeDeclaration<?> type, String name, int arity) {
        Set<TypeDeclaration<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<TypeDeclaration<?>> queue = new ArrayDeque<>();
        queue.add(type);
        while (!queue.isEmpty()) {
            TypeDeclaration<?> t = queue.poll();
            if (!seen.add(t)) continue;
            List<MethodDeclaration> found = t.getMethodsByName(name).stream().filter(m -> accepts(m, arity)).toList();
            if (!found.isEmpty()) return found;
            for (ClassOrInterfaceType s : supertypes(t)) {
                TypeDeclaration<?> st = types.get(s.getNameAsString());
                if (st != null) queue.add(st);
            }
        }
        return List.of();
    }

    /** The same method in the application types extending or implementing its class. */
    private List<MethodDeclaration> overrides(MethodDeclaration m) {
        List<MethodDeclaration> out = new ArrayList<>();
        Set<TypeDeclaration<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<TypeDeclaration<?>> queue = new ArrayDeque<>();
        TypeDeclaration<?> from = enclosing(m);
        if (from != null) queue.add(from);
        while (!queue.isEmpty()) {
            for (TypeDeclaration<?> sub : subtypes.getOrDefault(queue.poll().getNameAsString(), List.of())) {
                if (!seen.add(sub)) continue;
                queue.add(sub);
                sub.getMethodsByName(m.getNameAsString()).stream()
                        .filter(x -> x.getParameters().size() == m.getParameters().size()).forEach(out::add);
            }
        }
        return out;
    }

    private static boolean accepts(CallableDeclaration<?> c, int arity) {
        int n = c.getParameters().size();
        return arity < 0 || n == arity || n > 0 && c.getParameter(n - 1).isVarArgs() && arity >= n - 1;
    }

    /** The entity of a Spring Data repository ({@code extends JpaRepository<Book, Long>}, also through a base one). */
    private Optional<String> repositoryEntity(TypeDeclaration<?> t) {
        return repositoryEntity(t, 0);
    }

    private Optional<String> repositoryEntity(TypeDeclaration<?> t, int depth) {
        if (!(t instanceof ClassOrInterfaceDeclaration c) || !c.isInterface() || depth > 5) return Optional.empty();
        for (ClassOrInterfaceType s : c.getExtendedTypes()) {
            if (s.getNameAsString().endsWith("Repository")) {
                Optional<String> e = s.getTypeArguments().flatMap(a -> a.stream().map(EndpointLint::simple)
                        .filter(lint.entities()::contains).findFirst());
                if (e.isPresent()) return e;
            }
            TypeDeclaration<?> parent = types.get(s.getNameAsString());
            if (parent != null) {
                Optional<String> e = repositoryEntity(parent, depth + 1);
                if (e.isPresent()) return e;
            }
        }
        return Optional.empty();
    }

    private static List<ClassOrInterfaceType> supertypes(TypeDeclaration<?> t) {
        List<ClassOrInterfaceType> out = new ArrayList<>();
        if (t instanceof ClassOrInterfaceDeclaration c) {
            out.addAll(c.getExtendedTypes());
            out.addAll(c.getImplementedTypes());
        } else if (t instanceof RecordDeclaration r) {
            out.addAll(r.getImplementedTypes());
        } else if (t instanceof EnumDeclaration e) {
            out.addAll(e.getImplementedTypes());
        }
        return out;
    }

    private static boolean controller(TypeDeclaration<?> t) {
        return annotation(t, "RestController").isPresent() || annotation(t, "Controller").isPresent();
    }

    private boolean rest(MethodDeclaration m) {
        TypeDeclaration<?> t = enclosing(m);
        if (annotation(m, "ResponseBody").isPresent() || t != null && (annotation(t, "RestController").isPresent()
                || annotation(t, "ResponseBody").isPresent())) return true;
        return t != null && subtypes.getOrDefault(t.getNameAsString(), List.of()).stream()
                .anyMatch(s -> annotation(s, "RestController").isPresent());
    }

    private boolean associationNamed(String field) {
        return lint.entities().stream().flatMap(e -> lint.associations(e).stream()).anyMatch(m -> m.name().equals(field));
    }

    private static Optional<String> property(String method, int arity) {
        return arity > 0 || !method.matches("get[A-Z].*") ? Optional.empty()
                : Optional.of(Character.toLowerCase(method.charAt(3)) + method.substring(4));
    }

    private static String getter(String field) {
        return "get" + Character.toUpperCase(field.charAt(0)) + field.substring(1);
    }

    private static Optional<AnnotationExpr> annotation(com.github.javaparser.ast.nodeTypes.NodeWithAnnotations<?> n, String name) {
        return n.getAnnotations().stream().filter(a -> a.getName().getIdentifier().equals(name)).findFirst();
    }

    private static TypeDeclaration<?> enclosing(Node n) {
        for (Node p = n; p != null; p = p.getParentNode().orElse(null)) if (p instanceof TypeDeclaration<?> t) return t;
        return null;
    }

    private Site site(Node n) {
        Source s = sourceOf.get(n.findCompilationUnit().orElseThrow());
        // a chained call starts lines above its own name
        Node at = n instanceof MethodCallExpr m ? m.getName() : n instanceof MethodDeclaration d ? d.getName() : n;
        int line = at.getBegin().map(p -> p.line).orElse(1);
        String text = s.text().lines().skip(line - 1L).findFirst().orElse("").strip();
        return new Site(s.rel(), line, text.length() > 140 ? text.substring(0, 137) + "..." : text);
    }

    private static Optional<Path> sourceRoot(Path file, CompilationUnit cu) {
        Path dir = file.getParent();
        String pkg = cu.getPackageDeclaration().map(NodeWithName::getNameAsString).orElse("");
        for (int i = pkg.isEmpty() ? 0 : pkg.split("\\.").length; i > 0 && dir != null; i--) dir = dir.getParent();
        return Optional.ofNullable(dir).filter(d -> file.equals(d.resolve(pkg.replace('.', '/')).resolve(file.getFileName())));
    }
}
