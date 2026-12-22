package io.github.anthonydeseille.flairquery.analyzer.lint;

import io.github.anthonydeseille.flairquery.analyzer.lint.EagerLint.Finding;
import io.github.anthonydeseille.flairquery.analyzer.lint.EagerLint.Site;
import io.github.anthonydeseille.flairquery.analyzer.lint.EagerLint.Verdict;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What a change (a pull request) does to the EAGER associations: the lint of the base and of the head compared
 * by association ({@code Entity.field}), so that only what the change introduces is reported, never the existing
 * debt. A change that removes the last call to a getter makes its association never read although the
 * annotation's line is untouched: comparing verdicts catches it, filtering on the changed lines would not.
 *
 * <p>Warnings: a new association left EAGER and never read, an association no longer read. Notices: a new one
 * read or undetermined, one that becomes read (EAGER loads it everywhere, a {@code JOIN FETCH} where it is read
 * may be the better fix) or undetermined, one no longer EAGER.</p>
 */
public final class LintDiff {

    public enum Kind { NEW, NO_LONGER_READ, NOW_READ, NOW_UNDETERMINED, NO_LONGER_EAGER }

    /** One change; {@code site} is where to annotate (null when the association is gone from the head). */
    public record Change(Kind kind, boolean warning, String association, Verdict before, Verdict after,
                         Site site, String message, Map<String, Verdict> endpoints) {
        Change(Kind kind, boolean warning, String association, Verdict before, Verdict after, Site site, String message) {
            this(kind, warning, association, before, after, site, message, Map.of());
        }
    }

    private LintDiff() { }

    /**
     * The same, each change naming the endpoints of the head that load the association and whether they read it
     * ({@link EndpointLint}), and those on which this change turned it from read to never read, or the reverse.
     */
    public static List<Change> compare(List<Finding> base, List<Finding> head,
                                       List<EndpointLint.Report> baseEndpoints, List<EndpointLint.Report> headEndpoints) {
        Map<String, Map<String, Verdict>> before = perEndpoint(baseEndpoints);
        Map<String, Map<String, Verdict>> after = perEndpoint(headEndpoints);
        List<Change> out = new ArrayList<>();
        for (Change c : compare(base, head)) {
            Map<String, Verdict> now = after.getOrDefault(c.association(), Map.of());
            Map<String, Verdict> was = before.getOrDefault(c.association(), Map.of());
            String summary = c.kind() == Kind.NO_LONGER_EAGER ? "" : endpoints(now, was);
            out.add(new Change(c.kind(), c.warning(), c.association(), c.before(), c.after(), c.site(),
                    summary.isEmpty() ? c.message() : c.message() + "\n" + summary, now));
        }
        return out;
    }

    /** Association -> endpoint -> verdict on that endpoint. */
    static Map<String, Map<String, Verdict>> perEndpoint(List<EndpointLint.Report> reports) {
        Map<String, Map<String, Verdict>> out = new LinkedHashMap<>();
        for (EndpointLint.Report r : reports) {
            for (EndpointLint.Use u : r.uses()) {
                out.computeIfAbsent(u.association().association(), k -> new java.util.TreeMap<>()).put(r.endpoint(), u.verdict());
            }
        }
        return out;
    }

    /** "Endpoints: never read on A, B; read on C. Changed: D read -> never read." */
    static String endpoints(Map<String, Verdict> now, Map<String, Verdict> was) {
        if (now.isEmpty() && was.isEmpty()) return "Endpoints: none loads it.";
        List<String> parts = new ArrayList<>();
        for (Verdict v : Verdict.values()) {
            List<String> e = now.entrySet().stream().filter(x -> x.getValue() == v).map(Map.Entry::getKey).toList();
            if (!e.isEmpty()) parts.add(v.name().toLowerCase(java.util.Locale.ROOT).replace('_', ' ') + " on " + names(e));
        }
        List<String> changed = new ArrayList<>();
        for (Map.Entry<String, Verdict> x : now.entrySet()) {
            Verdict b = was.get(x.getKey());
            if (b != null && b != x.getValue()) changed.add(x.getKey() + " " + word(b) + " -> " + word(x.getValue()));
        }
        for (String e : was.keySet()) if (!now.containsKey(e)) changed.add(e + " no longer loads it");
        String out = parts.isEmpty() ? "Endpoints: none loads it any more." : "Endpoints: " + String.join("; ", parts) + ".";
        return changed.isEmpty() ? out : out + " Changed by this change: " + names(changed) + ".";
    }

    private static String word(Verdict v) {
        return v.name().toLowerCase(java.util.Locale.ROOT).replace('_', ' ');
    }

    private static String names(List<String> l) {
        return String.join(", ", l.subList(0, Math.min(5, l.size()))) + (l.size() > 5 ? " and " + (l.size() - 5) + " more" : "");
    }

    public static List<Change> compare(List<Finding> base, List<Finding> head) {
        Map<String, Finding> before = index(base);
        Map<String, Finding> after = index(head);
        List<Change> out = new ArrayList<>();
        for (Finding h : after.values()) {
            Finding b = before.get(h.association());
            String eager = h.annotation() + (h.explicit() ? " with fetch = EAGER" : " left EAGER (JPA default)");
            if (b == null) {
                out.add(new Change(Kind.NEW, h.verdict() == Verdict.NEVER_READ, h.association(), null, h.verdict(),
                        h.declaration(), h.association() + ": new " + eager + ", " + describe(h) + " -> "
                        + h.candidateFix()));
            } else if (h.verdict() == Verdict.NEVER_READ && b.verdict() != Verdict.NEVER_READ) {
                String was = b.verdict() == Verdict.READ ? "read before this change, at " + sites(b.reads())
                        : "undetermined before this change (" + sites(b.undetermined()) + ")";
                out.add(new Change(Kind.NO_LONGER_READ, true, h.association(), b.verdict(), h.verdict(),
                        h.declaration(), h.association() + " (" + eager + ") is no longer read: " + was + " -> "
                        + h.candidateFix()));
            } else if (h.verdict() == Verdict.READ && b.verdict() != Verdict.READ) {
                Site at = firstNew(h.reads(), b.reads(), h.declaration());
                out.add(new Change(Kind.NOW_READ, false, h.association(), b.verdict(), h.verdict(), at,
                        h.association() + " (" + eager + ") is now read here: EAGER loads it on every query of "
                        + h.entity() + "; " + h.candidateFix()));
            } else if (h.verdict() == Verdict.UNDETERMINED && b.verdict() != Verdict.UNDETERMINED) {
                Site at = firstNew(h.undetermined(), b.undetermined(), h.declaration());
                out.add(new Change(Kind.NOW_UNDETERMINED, false, h.association(), b.verdict(), h.verdict(), at,
                        h.association() + " (" + eager + ") may now be read by reflection: " + at.detail()
                        + "; " + h.candidateFix()));
            }
        }
        for (Finding b : before.values()) {
            if (!after.containsKey(b.association())) {
                out.add(new Change(Kind.NO_LONGER_EAGER, false, b.association(), b.verdict(), null, null,
                        b.association() + " is no longer an EAGER to-one association (was " + b.verdict() + ")"));
            }
        }
        return out;
    }

    private static Map<String, Finding> index(List<Finding> findings) {
        Map<String, Finding> m = new LinkedHashMap<>();
        for (Finding f : findings) m.putIfAbsent(f.association(), f);
        return m;
    }

    private static String describe(Finding f) {
        return switch (f.verdict()) {
            case NEVER_READ -> "never read";
            case READ -> "read at " + sites(f.reads());
            case UNDETERMINED -> "undetermined (" + sites(f.undetermined()) + ")";
        };
    }

    /** The first head site absent from the base (lines move: compared by file and detail), else {@code fallback}. */
    private static Site firstNew(List<Site> head, List<Site> base, Site fallback) {
        Set<String> known = new LinkedHashSet<>();
        for (Site s : base) known.add(s.file() + "\n" + s.detail());
        for (Site s : head) if (!known.contains(s.file() + "\n" + s.detail())) return s;
        return head.isEmpty() ? fallback : head.get(0);
    }

    static String sites(List<Site> sites) {
        List<String> l = new ArrayList<>();
        for (Site s : sites.subList(0, Math.min(3, sites.size()))) {
            String file = s.file().substring(s.file().lastIndexOf('/') + 1);
            l.add(file + ":" + s.line());
        }
        return String.join(", ", l) + (sites.size() > 3 ? " and " + (sites.size() - 3) + " more" : "");
    }
}
