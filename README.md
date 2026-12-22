# FlairQuery

**SQL and endpoint analysis for Java / Spring / JPA applications, on Kubernetes.**

> **"Agent" means a Java agent here, not an AI agent.** The FlairQuery agent is a jar loaded with
> `-javaagent:` that instruments bytecode (ByteBuddy), like OpenTelemetry or JaCoCo agents. Its behaviour is
> fully deterministic, and **no LLM is involved in phase 1**. An LLM only appears in phase 4, in a separate
> component (the analyzer), and every proposal it makes must be proven by measurements.

The agent instruments the application **without any code change** and tags every SQL statement with the
HTTP endpoint and the calling line of code:

```sql
/* fq:app=demo-app,endpoint=GET /authors,caller=io.github.anthonydeseille.flairquery.demo.web.AuthorController#toDto:47 */
select b1_0.author_id, ... from book b1_0 left join publisher p1_0 on ... where b1_0.author_id=?
```

It also counts and times SQL statements per HTTP request, detects **N+1** patterns, and exposes Prometheus
metrics and JSON views. Later phases add correlation with `pg_stat_statements` / `auto_explain`,
per-endpoint profiles, proven fixes opened as merge requests, infrastructure right-sizing and a Kubernetes
operator: see [docs/ROADMAP.md](docs/ROADMAP.md).

> **Non-negotiable constraints**: read-only on the database, no SQL rewriting other than the tag comment,
> absolute fail-safe (the tool never impacts the observed application), can be fully disabled
> (`FQ_ENABLED=false`), no external service and no LLM in phase 1.

## Contents

- [Phase 1 status](#phase-1-status) / [Phase 2 status](#phase-2-status) / [Phase 3 status](#phase-3-status)
- [JPA profile and findings (phase 3)](#jpa-profile-and-findings-phase-3)
- [Repository layout](#repository-layout)
- [Quick start (local, no Kubernetes)](#quick-start-local-no-kubernetes)
- [Installing the agent on an application](#installing-the-agent-on-an-application)
- [Configuration](#configuration)
- [The SQL tag](#the-sql-tag)
- [HTTP endpoints and sample output](#http-endpoints-and-sample-output)
- [Demo app and traps](#demo-app-and-traps)
- [Corpus](#corpus)
- [Tests and CI](#tests-and-ci)
- [Measured overhead](#measured-overhead)
- [Analyzer (phase 4)](#analyzer-phase-4) / [Merge requests (phase 5)](#merge-requests-phase-5) /
  [Static EAGER analysis (`lint`)](#static-eager-analysis-lint)
- [Collector (phase 2)](#collector-phase-2)
- [Kubernetes (kind) and K9s plugin](#kubernetes-kind-and-k9s-plugin)
- [Fail-safe guarantees](#fail-safe-guarantees)
- [Known limitations](#known-limitations)
- [License](#license)

## Phase 1 status

| Step | Content | Status |
|---|---|---|
| Agent — tagging | `fq:` tag (endpoint + caller) on JDBC, servlet request context | ✅ |
| Agent — measurement + HTTP | Per-HTTP-request counts and timings, N+1, `/metrics`, `/fq/top`, `/fq/nplusone` | ✅ |
| Demo app + traps | Spring Boot 3.5, Hibernate 6.6, 7 traps + 1 witness ([TRAPS.md](demo-app/TRAPS.md)) | ✅ |
| Corpus S and M | Deterministic generator, streamed `COPY`, Open Library extract | ✅ |
| Integration tests | Testcontainers + the real agent jar, GitHub Actions CI | ✅ |
| Overhead | p50/p99 latency and startup time with and without the agent | ✅ |
| kind + Kustomize deployment | `dev` / `e2e` / `pool-overflow` overlays, injection through an initContainer | ✅ |
| K9s plugin | `/fq/top`, `/fq/nplusone`, `/fq/endpoints` from K9s | ✅ |
| kind E2E + E2E CI | `make e2e`, ephemeral `fq-e2e` namespace, GitHub Actions on pull requests | ✅ |

## Phase 2 status

| Step | Content | Status |
|---|---|---|
| Shared core | `flairquery-core`: `SqlTag`, `SqlNormalizer` (agent + collector) | ✅ |
| PostgreSQL config + fq-store | JSON server log, `fq_reader` grants, the collector's own database | ✅ |
| Statistics snapshots | `pg_stat_statements` + `pg_stat_user_tables` deltas (baseline, resets, evictions) | ✅ |
| auto_explain | exact per-execution endpoint/caller attribution, plan shapes, values masked | ✅ |
| pg_stats, marks, compare | value-free column statistics, named marks, before/after comparison | ✅ |
| kind, K9s, scorecard | collector Deployment, K9s views on the collector pod, trap scorecard in the e2e | ✅ |

## Phase 3 status

| Step | Content | Status |
|---|---|---|
| Hibernate / Spring hooks | entities loaded, lazy loads, in-memory pagination (HHH90003004), transactions, open-in-view | ✅ |
| Per-request accounting | rows read per statement, statements triggered by each lazy load | ✅ |
| Entity model + getters | `@Entity` model from annotations (JPA default fetch types, large columns), attributes really read | ✅ |
| Detection rules | `/fq/findings`: N+1 with its cause, useless EAGER, over-fetching, in-memory pagination, open-in-view | ✅ |
| Collector ↔ agent | HTTP request counts from the agent, before/after comparisons per request | ✅ |
| Scorecard, e2e, overhead, K9s | 7/7 traps detected, witness clean; findings in K9s (`Shift-W`) | ✅ |

## Repository layout

```
flairquery/
├── core/           flairquery-core: shared fq: tag format/parser and SQL normalizer (no dependency)
├── collector/      flairquery-collector: phase 2 PostgreSQL collector
├── analyzer/       flairquery-analyzer: phase 4 fixes (templates + LLM) proven before being proposed, phase 5 merge requests (regression tests, GitHub), phase 6 sizing (size, prove-infra, mr-infra), static EAGER analysis (lint), trap scorecards
├── agent/          flairquery-agent: Java 21 agent (relocated ByteBuddy, dependency-free shaded jar)
├── demo-app/       flairquery-demo-app: target Spring Boot app, traps documented in TRAPS.md
├── it/             flairquery-it: integration tests (Testcontainers + real agent)
├── corpus/         data generator (Python stdlib), COPY loading, Open Library extract
├── deploy/         PostgreSQL config, local Compose, kind config, images, Kustomize (k8s/)
├── k9s/            K9s plugin (plugins.yaml) and its view script (fq-view.sh)
├── scripts/        traffic (traffic.sh), overhead (bench.sh), e2e (e2e.sh), trap scorecard (scorecard.py)
├── docs/ROADMAP.md phases 2 to 7 (design guide)
└── Makefile        entry point (make help)
```

Maven multi-module build (`./mvnw`, nothing to install), `groupId io.github.anthonydeseille.flairquery`.
The demo app does **not** inherit from the FlairQuery parent and does not depend on the agent.

## Quick start (local, no Kubernetes)

Requirements: JDK 21+, Docker (Docker Desktop, colima…), Python 3, `psql`, `jq`.

```bash
# terminal 1: instrumented PostgreSQL 16 (Docker) + demo app with the agent, in the foreground
make demo-local

# terminal 2
make seed-local PROFILE=S          # ~99k rows, ~15 s (PROFILE=M: 3.65M rows, 1.25 GB, 5-8 min)
make traffic-local                 # calls every demo endpoint
curl -s localhost:9464/fq/nplusone | jq
curl -s 'localhost:9464/fq/top?limit=5' | jq
curl -s localhost:9464/metrics | grep '^fq_'
```

The tags are visible on the database side:

```bash
docker exec flairquery-local-postgres-1 psql -U flairquery -d flairquery \
  -c "select calls, left(query, 160) from pg_stat_statements where query like '/* fq:%' order by total_exec_time desc limit 5"
```

`make demo-local-clean` stops PostgreSQL **and deletes its volume**. `make help` lists every target.

## Installing the agent on an application

The agent is a single jar with no transitive dependency (ByteBuddy is relocated under
`io.github.anthonydeseille.flairquery.shaded`):

```bash
./mvnw -B -q -pl agent package -DskipTests      # → agent/target/flairquery-agent.jar

FQ_APP_NAME=my-app FQ_BASE_PACKAGES=com.mycompany \
  java -javaagent:/path/flairquery-agent.jar -jar my-app.jar
```

Without changing the command line (containers):

```bash
export JAVA_TOOL_OPTIONS="-javaagent:/fq/agent.jar"
```

On Kubernetes, an initContainer copies the jar into an `emptyDir` mounted at `/fq` (see [Kubernetes](#kubernetes-kind-and-k9s-plugin)).
In phase 7, an admission webhook will do the injection.

Instrumentation points:

| Point | Purpose |
|---|---|
| `jakarta.servlet.http.HttpServlet#service(HttpServletRequest, HttpServletResponse)` and overrides | opens / closes the request context (ThreadLocal + depth counter, cleaned even on exceptions) |
| `java.sql.Connection#prepareStatement(String, …)` (every implementation, driver and pool) | adds the tag, remembers the statement's SQL (weak map) |
| `java.sql.Statement#execute / executeQuery / executeUpdate / executeLargeUpdate(String, …)` | tag + measurement |
| no-argument `execute*()` / `executeBatch()` (prepared statements) | measurement |
| `Statement#addBatch(String)` | tag |

Verified compatibility: HikariCP 6 (both proxy **and** driver instrumented, tagged and counted once),
pgjdbc 42.7, H2 2.3, Hibernate 6.6, Spring Boot 3.5 (fat jar), Java 21 and 25.

## Configuration

| Variable | Default | Purpose |
|---|---|---|
| `FQ_ENABLED` | `true` | `false`: the agent does not install anything (no transformation, no port) |
| `FQ_APP_NAME` | `unknown-app` | application name in the tag and the metrics |
| `FQ_BASE_PACKAGES` | *(empty)* | application packages used to find the `caller` (comma-separated). Empty: first frame outside well-known frameworks |
| `FQ_NPLUSONE_THRESHOLD` | `5` | N+1 when the same normalized SQL runs **more than** N times in one HTTP request |
| `FQ_SAMPLING_RATE` | `1.0` | fraction of HTTP requests tagged and measured (decided per request) |
| `FQ_HTTP_PORT` | `9464` | port of the agent's HTTP server (`0` = any free port) |
| `FQ_LOG_LEVEL` | `INFO` | `DEBUG` lists instrumented classes and every HTTP request |
| `FQ_PROFILE` | `true` | phase 3 JPA profile: Hibernate and Spring transaction hooks, rows read, `/fq/profile`, `/fq/findings` |
| `FQ_PROFILE_ENTITIES` | `true` | entity model and getter tracking of `@Entity` classes (attributes really read); needs `FQ_PROFILE` |
| `FQ_PROFILE_SAMPLE` | `1.0` | fraction of the sampled HTTP requests that are profiled (e.g. `0.1` in production) |

An invalid value is logged and replaced by its default: configuration never prevents startup.

## The SQL tag

```
/* fq:app=<FQ_APP_NAME>,endpoint=<METHOD pattern>,caller=<class#method:line> */ <original SQL>
```

- **endpoint**: Spring's `HandlerMapping.bestMatchingPattern` attribute, read by reflection (no Spring
  dependency), e.g. `GET /authors/{id}`. Before handler mapping (filters) or outside Spring MVC: the raw
  URI. Outside any HTTP request (startup, Liquibase, schedulers): `none`.
- **caller**: first frame in `FQ_BASE_PACKAGES` found with `StackWalker`, skipping Spring CGLIB,
  Hibernate, ByteBuddy and JDK proxies and lambdas. The result is cached per frame.
- **Escaping**: every value goes through an ASCII allow-list. Excluded characters include `*`
  (PostgreSQL block comments nest, so a `/*` inside a value would swallow the query), quotes, `\`, `?`,
  `;`, `,`, `=` and control characters. Each value is truncated to 200 characters.
- **Idempotent**: SQL that already starts with `/* fq:` is not tagged again.
- **No other change**: the original SQL follows the comment, untouched (tested).
- `prepareCall` is **not** tagged: the JDBC escape syntax `{call …}` must stay first.

Formatting and parsing live in a single class (`SqlTag`, module `flairquery-core`), shared by the agent (embedded in its shaded jar) and the phase 2 collector.

## HTTP endpoints and sample output

JDK HTTP server, read-only (`GET` only), on a daemon thread.

| Path | Content |
|---|---|
| `/metrics` | Prometheus text format 0.0.4 |
| `/fq/top?limit=N` | top SQL statements by total time (endpoint, caller, calls, timings) |
| `/fq/nplusone` | detected N+1 patterns |
| `/fq/endpoints` | per-endpoint summary (HTTP requests, SQL statements, timings) |
| `/fq/profile` | phase 3 per-endpoint JPA profile: statements, rows and SQL time per request, entities loaded and attributes read, lazy loads (inside / outside a transaction, triggering statements), in-memory pagination, open-in-view, findings |
| `/fq/findings` | phase 3 findings of every endpoint, most severe first, each with its evidence and the kind of fix |
| `/fq/model` | entity models read from the `@Entity` annotations (attributes, fetch types with JPA defaults, large columns) |
| `/fq/jvm` | phase 6 sizing signals from the platform MXBeans: heap, non-heap, memory pools (peak, usage after GC), buffer pools, GC count and time, threads, the memory and CPUs the JVM sees, `MaxRAMPercentage` and the other sizing flags, process RSS (Linux), HikariCP pools (from their MBeans: `spring.datasource.hikari.register-mbeans=true`) with the peaks of active connections and waiting threads sampled every second; also in `/metrics` (`fq_jvm_*`, `fq_hikari_connections`) |
| `/fq/health` | `{"status":"UP"}` |

JSON responses carry `schemaVersion` (currently `1`). Every in-memory structure is bounded (500 endpoints,
5,000 SQL statements, 1,000 N+1 entries); beyond that, new keys are ignored and counted in `fq_dropped`.

Real output (demo app, profile M, `make traffic-local` × 2):

**`/fq/nplusone`**

```json
{
  "schemaVersion": 1,
  "app": "demo-app",
  "threshold": 5,
  "nplusone": [
    {
      "endpoint": "GET /authors",
      "sql": "select b1_0.author_id,b1_0.id,b1_0.description,b1_0.isbn,b1_0.publication_year,p1_0.id,p1_0.country,p1_0.name,b1_0.title from book b1_0 left join publisher p1_0 on p1_0.id=b1_0.publisher_id where b1_0.author_id=?",
      "caller": "io.github.anthonydeseille.flairquery.demo.web.AuthorController#toDto:47",
      "occurrences": 2,
      "maxQueriesPerRequest": 20,
      "lastQueriesPerRequest": 20,
      "totalQueries": 40,
      "totalTimeMs": 219.779,
      "lastSeen": "2026-11-23T07:47:43.749Z"
    }
  ]
}
```

The caller points at the **controller**: the N+1 happens in the web layer, outside any transaction, which
only works because of `open-in-view` (traps 1 and 6).

**`/fq/top?limit=2`**

```json
{
  "schemaVersion": 1,
  "app": "demo-app",
  "generatedAt": "2026-11-23T07:48:22.999384Z",
  "top": [
    {
      "endpoint": "GET /reviews/ranking",
      "sql": "select r1_0.id,r1_0.book_id,r1_0.rating,r1_0.reviewer_name,r1_0.created_at from review r1_0 order by r1_0.created_at desc,r1_0.comment offset ? rows fetch first ? rows only",
      "caller": "io.github.anthonydeseille.flairquery.demo.web.ReviewController#ranking:39",
      "callers": ["io.github.anthonydeseille.flairquery.demo.web.ReviewController#ranking:39"],
      "calls": 2,
      "totalTimeMs": 49132.076,
      "avgTimeMs": 24566.038,
      "maxTimeMs": 25048.498
    },
    {
      "endpoint": "GET /authors/with-books",
      "sql": "select p1_0.id,p1_0.country,p1_0.name from publisher p1_0 where p1_0.id=?",
      "caller": "io.github.anthonydeseille.flairquery.demo.service.AuthorService#withBooks:28",
      "callers": ["io.github.anthonydeseille.flairquery.demo.service.AuthorService#withBooks:28"],
      "calls": 9808,
      "totalTimeMs": 14068.034,
      "avgTimeMs": 1.434,
      "maxTimeMs": 6.648
    }
  ]
}
```

On profile M, the on-disk sort of trap 7 costs 25 s per call (`work_mem=64kB`, 3M rows).

**`/metrics`** (excerpt)

```
fq_queries_count{app="demo-app",endpoint="GET /authors"} 44
fq_queries_time_seconds{app="demo-app",endpoint="GET /authors"} 0.310398289
fq_nplusone{app="demo-app",endpoint="GET /authors"} 2
fq_http_requests_count{app="demo-app",endpoint="GET /authors"} 2
fq_queries_count{app="demo-app",endpoint="GET /publishers/{id}"} 2
fq_nplusone{app="demo-app",endpoint="GET /publishers/{id}"} 0
fq_agent_errors{app="demo-app"} 0
fq_agent_active{app="demo-app"} 1
```

| Metric | Type | Meaning |
|---|---|---|
| `fq_queries_count` | counter | SQL statements executed, per endpoint |
| `fq_queries_time_seconds` | counter | cumulative SQL time (JDBC `execute*` calls) |
| `fq_nplusone` | counter | HTTP requests in which an N+1 was detected |
| `fq_http_requests_count` / `fq_http_time_seconds` | counter | observed (sampled) HTTP requests |
| `fq_agent_errors` | counter | internal agent errors (never propagated) |
| `fq_agent_active` | gauge | `0` once the circuit breaker has opened |
| `fq_dropped` | counter | entries ignored because an in-memory bound was reached |

**Logs**: one-line JSON on stdout; each N+1 is logged once per (endpoint, SQL):

```json
{"ts":"2026-11-23T07:47:02.207691Z","level":"WARN","logger":"flairquery-agent","msg":"N+1 detected","endpoint":"GET /authors","sql":"select b1_0.author_id,... where b1_0.author_id=?","caller":"io.github.anthonydeseille.flairquery.demo.web.AuthorController#toDto:47","queriesInRequest":20,"threshold":5}
```

**PostgreSQL side** (`pg_stat_statements.query`):

```
/* fq:app=demo-app,endpoint=GET /authors,caller=io.github.anthonydeseille.flairquery.demo.service.AuthorService#firstAuthors:23 */ select count(a1_0.id) from author a1_0
```

## Demo app and traps

Spring Boot 3.5.16, Hibernate 6.6, PostgreSQL 16, schema managed by Liquibase (data is never loaded by
Liquibase). Entities `Author`, `Book`, `Publisher`, `Review`.

| # | Trap | Endpoint |
|---|---|---|
| 1 | N+1 authors → books | `GET /authors?limit=20` |
| 2 | `@ManyToOne` EAGER by default (`Book → Publisher`), never read | `GET /books?limit=50` |
| 3 | Over-fetching: full entities loaded for 2 fields | `GET /books/titles?authorId=7` |
| 4 | Filter on a non-indexed column | `GET /reviews/search?reviewer=Alice%20Martin%2000000` |
| 5 | `JOIN FETCH` + pagination (HHH90003004) | `GET /authors/with-books?prefix=Al&size=5` |
| 6 | `spring.jpa.open-in-view=true` left at its default | global |
| 7 | Large sort spilling to disk | `GET /reviews/ranking?page=400&size=50` |
| ✓ | Clean witness | `GET /publishers/1` |

[demo-app/TRAPS.md](demo-app/TRAPS.md) is the **ground truth**: expected signal, phase 1 detection and
expected fix for each trap. Verified end to end: N+1 and EAGER detected, seq scan, `external merge Disk`
and `temp_blks_written`, `HHH90003004` and `open-in-view` warnings, witness never flagged.

## Corpus

Data is loaded **only through `COPY`**, generated as a stream (no CSV on disk), deterministic (fixed
seed). Details, volumes and the Open Library extract: [corpus/README.md](corpus/README.md).

| Profile | Usage | Rows | Disk | Local load time |
|---|---|---|---|---|
| S | Testcontainers, CI | ~99k | 41 MB | ~15 s |
| M | fq-dev, kind e2e | ~3.65M (+ Open Library extract) | 1.25 GB | 5 to 8 min |
| L | out of phase 1 | tens of millions | — | extension point |

## Tests and CI

```bash
make test      # unit tests: agent (52) + corpus (6)
make verify    # + demo app (Testcontainers) + it/ integration (11), ~2 min, Docker required
```

| Level | What is verified |
|---|---|
| Agent unit tests | tag format, escaping of hostile values, caller resolution (CGLIB/JDK proxies, lambdas), configuration, SQL normalization, N+1, Prometheus output, HTTP server (daemon threads, busy port), fail-safe, real instrumentation on H2 and HikariCP |
| Corpus unit tests | determinism, volumes, skewed distribution, foreign keys, Open Library mapping |
| Integration (`it/`) | PostgreSQL 16 + corpus S + demo app in a separate JVM with the **real** jar: tag in `pg_stat_statements`, N+1 detected and witness not, one query counted through Hikari, `FQ_ENABLED=false`, injected faults without any effect on responses (compared byte for byte with a run without the agent), JVM exits when the app fails to start, shaded jar contains no foreign class |
| E2E (kind) | see [End-to-end test](#end-to-end-test): 13 assertions in an ephemeral namespace |
| CI | GitHub Actions, Java 21: unit + corpus + integration tests on every push; kind e2e on every pull request |

**Non-default Docker (colima…)**: the Makefile picks the socket of the active Docker context. To run
`./mvnw verify` directly:

```bash
export DOCKER_HOST=$(docker context inspect --format '{{.Endpoints.docker.Host}}')
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock   # colima only
```

## Measured overhead

`scripts/bench.sh` runs the same demo app against the same database, without then with the agent. It
measures single-client sequential latency (`curl`) after 200 warm-up requests per endpoint.

Measured on 2026-11-23: Intel i7-9750H Mac, JDK 25, PostgreSQL 16 in colima, profile M, agent with
`FQ_SAMPLING_RATE=1.0`:

| Endpoint | SQL statements / call | Requests | p50 without | p50 with | Δ p50 | p99 without | p99 with | Δ p99 |
|---|---|---|---|---|---|---|---|---|
| `/publishers/1` | 1 | 2000 | 5.88 ms | 6.13 ms | **+0.25 ms** | 8.87 ms | 9.46 ms | +0.59 ms |
| `/books?limit=50` | ~45 | 500 | 79.61 ms | 82.97 ms | **+3.36 ms** | 108.41 ms | 114.01 ms | +5.60 ms |
| `/authors?limit=20` | 22 | 200 | 129.32 ms | 132.37 ms | **+3.04 ms** | 182.45 ms | 186.62 ms | +4.17 ms |

How to read it: about **70 µs per SQL statement** (caller resolution with `StackWalker`, tagging,
measurement) and **~0.25 ms** on a single-query endpoint, i.e. 3 to 4 %. The cost grows with the number of
statements, so it is highest precisely on N+1 endpoints. Use `FQ_SAMPLING_RATE` to reduce it in
production. These figures are indicative (single client, development machine); a measurement under load
on kind will come with the e2e step.

### Phase 3 JPA profile

`scripts/bench.sh` now compares three configurations: no agent, agent without the JPA profile
(`FQ_PROFILE=false`), full agent. On the same machine, configurations **run alternately** (two rounds):

| Endpoint | p50 agent without profile | p50 full agent |
|---|---|---|
| `/publishers/1` | 7.98 / 9.75 ms | 8.07 / 8.13 ms |
| `/books?limit=50` | 109.97 / 119.58 ms | 113.93 / 125.53 ms |

The difference stays within the run-to-run noise of a busy laptop (about ±10 % for the same
configuration). A first sequential run (no agent, then agent, then profile) had suggested +1.4 ms on the
witness: drift between runs, not the profile, as the alternating runs showed.

**Startup under a CPU limit** (demo app image, `docker run --cpus 0.5 --memory 768m`, like the Kubernetes
limit) is where instrumentation costs show: the first version of the profile added **about 15 s**
(87 and 101 s instead of 79 and 77 s), because matching `java.sql.ResultSet` walked the type hierarchy of
every class loaded. With a name pre-filter (`*ResultSet*`, then the hierarchy check) and the `@Entity`
search limited to `FQ_BASE_PACKAGES`, three alternating pairs give **75.6 s without the profile and
74.2 s with it** on average: no measurable startup cost left.

## JPA profile and findings (phase 3)

The agent explains *why* an endpoint is expensive, from the JPA / Hibernate side, per HTTP request. It
instruments a handful of Hibernate 6 and Spring classes (the rest of `org.hibernate` stays ignored) and the
getters of the application's `@Entity` classes:

- **entities loaded** per type (`StatefulPersistenceContext#addEntity`), **lazy loads** of collections and
  proxies, with the statements they trigger, their caller, and whether they ran outside any Spring
  transaction;
- **rows read** per statement (`ResultSet#next`, counted once through pool proxies);
- **attributes really read**: the entity model is read from the annotations (JPA default fetch types,
  `TEXT` / `@Lob` / long columns), and the getters are tracked (application code, DTO mappers, Jackson);
- **in-memory pagination** (Hibernate's HHH90003004 warning, caught whatever the log level) and
  **open-in-view**.

`GET /fq/findings` turns this into findings with their evidence and the kind of fix (the fix itself is
phase 4's job, proven before being proposed):

| Finding | Rule | Kind of fix |
|---|---|---|
| `N_PLUS_ONE_LAZY` | a lazy association loaded more than `FQ_NPLUSONE_THRESHOLD` times per request | `@EntityGraph` / `JOIN FETCH`, or `@BatchSize` |
| `USELESS_EAGER` | an EAGER association (explicit or JPA default) never read while its targets are loaded | `fetch = LAZY` |
| `OVER_FETCHING` | entities whose large columns, or most columns, are never read | DTO / interface projection |
| `IN_MEMORY_PAGINATION` | HHH90003004 on the request | page the ids, then fetch |
| `OPEN_IN_VIEW` | lazy loads outside any transaction while open-in-view is active | `spring.jpa.open-in-view=false` + load in the service |

```
[HIGH] N_PLUS_ONE_LAZY   GET /authors
    N+1: Author.books is loaded lazily 20 times per request
    caller: io.github.anthonydeseille.flairquery.demo.web.AuthorController#toDto:47
    fix:    Fetch it with the parent query (@EntityGraph(attributePaths = "books") or JOIN FETCH), or batch it (@BatchSize / hibernate.default_batch_fetch_size)

[HIGH] USELESS_EAGER   GET /books
    Book.publisher is loaded EAGERly but never read: 49 Publisher per request for nothing
    fix:    Make it lazy: @ManyToOne(fetch = FetchType.LAZY), and fetch it explicitly where it is needed
```

With `FQ_COLLECTOR_AGENT_URL`, the collector also reads the agent's HTTP request counts, so before/after
comparisons are given **per request** (profile M, 1 traffic round before the index of trap 4 and 2 after:
`GET /reviews/search` 3,540 -> 3 ms of SQL per request, statements per request unchanged elsewhere).

## Analyzer (phase 4)

```mermaid
flowchart LR
    subgraph observe["Observe (phases 1-3)"]
        A["Agent<br/>/fq/findings, /fq/profile"]
        C["Collector<br/>plans, column stats"]
    end
    S[("Application<br/>source tree")]
    B["1. Evidence bundle<br/>finding + SQL + source files"]
    G["2. Fix generator<br/>templates (step 3), LLM (step 4)"]
    subgraph prover["3. Prover (throw-away copy)"]
        direction TB
        P1["copy app + apply patch<br/>build baseline and candidate"]
        P2["PostgreSQL (Testcontainers)<br/>seeded template, one clone per run"]
        P3["replay every endpoint<br/>baseline / candidate alternated"]
        P4{"identical JSON?<br/>finding gone? no new finding?<br/>fewer statements, less SQL time?"}
        P1 --> P2 --> P3 --> P4
    end
    R["Proven fix + report"]
    X["Rejected<br/>with reasons"]
    M["Merge request<br/>(phase 5, human review)"]
    A --> B
    C --> B
    S --> B
    B --> G --> P1
    P4 -- yes --> R --> M
    P4 -- no --> X
```

`flairquery-analyzer` turns every finding into an **evidence bundle**: the finding (agent JPA side, or
database side derived from the collector: `MISSING_INDEX`, `SORT_SPILL`), the endpoint's statements with
their cost and callers, and the **source files a fix would touch**, each with its role (entity, caller with
its line, repository, migration, configuration). No LLM is involved in this step.

```bash
make demo-local && make collector-local && make traffic-local    # three terminals, as above
make analyze-local                                               # -> target/analysis/<id>.json + index.json
```

A finding's id is stable (`kind|endpoint|subject` hashed): the same problem has the same id on every run.

### Prover

Nothing is proposed without proof. `prove` takes a finding id and one or more patches (`git diff` at the
repository root) and decides, for each, **ACCEPTED** or **REJECTED** (with the reasons):

```bash
git diff -- demo-app > /tmp/fix.patch && git checkout -- demo-app     # a fix, as a patch
make prove-local FINDING=useless-eager-24294e29 PATCH=/tmp/fix.patch  # needs Docker -> target/proofs/<finding>/
```

1. The application is copied (never modified in place), each patch applied on its own copy (a patch outside
   the application directory is refused), the baseline and every candidate built (`mvnw package`).
2. A throw-away PostgreSQL 16 (Testcontainers): the baseline creates the schema (its migrations), the data is
   loaded once (corpus S for the demo) into a template database; every run gets its own clone, so a candidate
   adding a migration never changes what the others see.
3. The baseline and each candidate run side by side with the agent: one pass over every request
   (`analyzer/requests-demo.txt`, responses recorded), then rounds **alternated** between baseline and
   candidate; an endpoint's cost is the **median** of its rounds (statements and SQL time per request, from
   `/fq/profile`).
4. Accepted only when: every response has the same status and a **strictly identical JSON** (reports give the
   JSON path, never the values); the finding is **gone**; **no new finding**; its endpoint runs **fewer
   statements and less SQL time** (or, same statements, at least 20 % less SQL time: an index); no other
   endpoint runs more statements or noticeably more SQL time. An endpoint running exactly the same SQL while
   no migration changed cannot be slowed down by the patch: its time difference is reported as noise; when a
   migration changed, the same holds only if every one of its statements keeps the same plan
   (`EXPLAIN (GENERIC_PLAN)` on both databases).
5. A database-side finding the agent cannot see (`MISSING_INDEX`) is reproduced from the plan of its
   statement on each database (`--bundles` gives its evidence): it is gone when the column is no longer a
   scan `Filter`; a statement that cannot be explained keeps the finding. Plans before / after are reported.

Validated on the demo (`ProverIT`, three hand-written patches for trap 2, profile S):

| Patch | Verdict | Why |
|---|---|---|
| `Book.publisher` `fetch = LAZY` | ACCEPTED | `GET /books` 45 -> 1 statement, ~90 -> ~3 ms SQL per request; the useless EAGER also disappears from `/books/titles` (501 -> 1 statement) and `/authors/with-books` (326 -> 2); JSON identical everywhere |
| DTO projection in reverse id order | REJECTED | faster and the finding is gone, but `/books?limit=50` JSON differs at `/0/id` |
| explicit `fetch = EAGER` | REJECTED | finding still reported, 45 -> 45 statements |

### Deterministic fixes (traps 2 and 4)

`fix` reads the bundles, generates a patch for every finding a template handles, merges identical patches
(the same cause seen on several endpoints is one fix) and proves them all against one baseline. Only an
ACCEPTED fix is proposed (`"proposed": true` in `target/fixes/index.json`, report in `target/fixes/proofs/`).

```bash
make analyze-local     # bundles -> target/analysis
make fix-local         # needs Docker -> target/fixes/<name>.patch + index.json
```

| Finding | Generator | Change |
|---|---|---|
| `USELESS_EAGER` | `lazy-association` | `@ManyToOne` / `@OneToOne` on the field -> `fetch = FetchType.LAZY` (arguments kept, `FetchType` import added if needed) |
| `MISSING_INDEX` | `index-migration` | new Liquibase changeset `CREATE INDEX CONCURRENTLY IF NOT EXISTS` (`runInTransaction:false`, with rollback), included at the end of the master changelog (YAML or XML); Flyway not handled yet |

Validated on the demo (`FixIT`, bundles from recorded agent + collector responses, profile S):

| Fix | Verdict | Proof |
|---|---|---|
| `lazy-book-publisher` (4 findings) | ACCEPTED | `/books` 45 -> 1 statement, `/books/titles` 501 -> 1, `/authors/with-books` 326 -> 2; JSON identical. Not accepted *for* the `GET /authors` finding alone (publishers were joined there: 22 -> 22 statements), but resolved there too |
| `index-review-reviewer-name` | ACCEPTED | plan `Index Scan using review_pkey` + `Filter reviewer_name` -> `Bitmap Index Scan using idx_review_reviewer_name`; `/reviews/search` ~14.7 -> ~2.6 ms SQL per request, same statement |

### LLM fixes (traps 1, 3, 5, 6)

The findings no template handles (N+1, over-fetching, `JOIN FETCH` + pagination, open-in-view), the ones a
template skips (a Flyway project) and every fix the prover rejects go to an LLM: Claude (`claude-opus-5-5`,
adaptive thinking, effort `high`) through the official Java SDK, behind an `LlmClient` interface (a local model
can be plugged in later). It never decides anything: its fix is one more candidate for the same prover.

- Input: the evidence bundle (finding, evidence, the endpoint's statements and callers), the source files it
  names, the list of the application's files (`src/` and build files only: documentation such as the demo's
  `TRAPS.md`, which spells out the expected fixes, is neither listed nor readable), the requests the proof
  replays, and the rules of the proof.
- Tools: `read_file` (any listed file), `propose_fix` (the whole new content of every changed or added file,
  paths checked to stay inside the application's sources), `no_fix` (with the reason).
- Retry: a REJECTED fix is sent back with its patch and the prover's reasons (`response changed: ... JSON
  differs at ...`, `new finding: ...`, `no measurable gain: ...`); the new fix is proven against a fresh
  baseline, up to `--llm-retries` (2) times. In `index.json` a retry has `attempt` and `replaces`.
- Templates first: the deterministic fixes of traps 2 and 4 cost nothing and stay identical from run to run.
- Data sent: the evidence (SQL with `?` placeholders, no values) and the application's source files. `--llm off`
  (or `make fix-local LLM=off`) keeps everything local, templates only.

```bash
export ANTHROPIC_API_KEY=...
make fix-local                     # templates + Claude, proven -> target/fixes ([RETRIES=2] [MODEL=...] [EFFORT=high])
make fix-local LLM=off             # templates only, no API call
make llm-it                        # LlmFixIT: traps 1, 3, 5, 6 end to end (real API calls, billed; not in make verify)
```

Validated on the demo (`LlmFixIT`, bundles from recorded agent + collector responses, profile S, 5 rounds):
all four traps fixed by Claude and proven at the **first attempt**, about 3 minutes and ~115k tokens (most of
the input read from the prompt cache).

| Trap | Fix written by the model | Proof (target endpoint, per request) | Also resolved |
|---|---|---|---|
| 1 N+1 `Author.books` | `GET /authors` built in a `@Transactional(readOnly = true)` service from two projections: the page of authors (id, name, no count query), then the titles of those authors in one `in (:ids)` query ordered by author, id | 22 -> 2 statements, ~58 -> ~9 ms SQL | open-in-view, over-fetching `Author` and `Book`, useless EAGER on `/authors` |
| 3 over-fetching `/books/titles` | JPQL constructor projection `select new BookTitleDto(b.id, b.title) ... order by b.id` | 501 -> 1 statement, ~398 -> ~6 ms SQL | useless EAGER on `/books/titles` |
| 5 `JOIN FETCH` + pagination | ids and names paged in SQL (`exists` a book, `order by a.id`, `LIMIT`), then the titles of that page in one query | 326 -> 2 statements, ~262 -> ~3 ms SQL | over-fetching `Author` and `Book`, useless EAGER on `/with-books` |
| 6 open-in-view | `spring.jpa.open-in-view: false` + the same service-side projections as trap 1 | 22 -> 2 statements, ~57 -> ~8 ms SQL | N+1, over-fetching, useless EAGER on `/authors` |

JSON strictly identical on every replayed request, no new finding, no other endpoint running more statements.
Limits: the demo's source comments name its traps (`TRAP 5: ... HHH90003004`), a hint a real application
does not give; the output of a model varies from run to run, which is why only the proof decides. The retry
path (rejection reasons sent back) is covered by unit tests with a scripted model; it was not needed here.

### Trap scorecard: fixed and proven

On the demo app, `fix` ends with the phase 4 scorecard (also in `target/fixes/scorecard.md`): a trap is FIXED
only when a fix ACCEPTED by the prover resolves its finding. `FixIT` (`make verify`, no API call) generates the
template fixes, replays the accepted LLM fixes from reference patches (`analyzer/src/test/resources/fixes`),
proves all of them against one baseline and asserts (patch names shortened):

```
trap scorecard (phase 4): 6/6 traps fixed and proven
  1  FIXED          N+1 authors -> books                   llm-trap1-...      [llm]              GET /authors: 22 -> 2 statements, 65.3 -> 9.3 ms SQL per request
  2  FIXED          @ManyToOne EAGER publisher             lazy-book-publisher [lazy-association] GET /books: 45 -> 1 statements, 52.2 -> 2.4 ms SQL per request
  3  FIXED          Over-fetching (book description)       llm-trap3-...      [llm]              GET /books/titles: 501 -> 1 statements, 424.4 -> 5.6 ms SQL per request
  4  FIXED          Missing index on review.reviewer_name  index-review-...   [index-migration]  GET /reviews/search: 1 -> 1 statements, 11.4 -> 1.8 ms SQL per request
  5  FIXED          JOIN FETCH + pagination                llm-trap5-...      [llm]              GET /authors/with-books: 326 -> 2 statements, 258.2 -> 3.7 ms SQL per request
  6  FIXED          open-in-view                           llm-trap6-...      [llm]              GET /authors: 22 -> 2 statements, 57.8 -> 7.9 ms SQL per request
  7  OUT_OF_SCOPE   Sort spilling to disk                  keyset pagination changes the API; work_mem is phase 6
  W  CLEAN          Witness GET /publishers/{id}           no fix targets it; JSON identical under every proven fix
```

The reference patches are the LLM's own output, frozen so that `make verify` stays free and deterministic; when
the demo changes and one no longer applies or proves, `make llm-it` asks the model again and its accepted patches
replace them. Trap 7 stays for later: its fix (keyset pagination) changes the API, and `work_mem` belongs to
phase 6, after the code fixes.

## Merge requests (phase 5)

Phase 5 turns the proven fixes into merge requests, one per fix, always left to a human review (never merged
automatically). Step 1, local and without any forge call: `mr` decides which fixes to open and writes each merge
request (branch, title, description, patch).

```bash
make fix-local         # proven fixes -> target/fixes
make mr-local          # dry run -> target/mr/<fix>/description.md + .patch, target/mr/index.json
```

Every merge request must be mergeable on its own, in any order:

1. only fixes the prover ACCEPTED; deterministic templates first, then the fixes resolving the most findings,
   then the smallest change;
2. a fix whose findings are all resolved by fixes already selected is **redundant**: not opened, named in the
   merge request that covers it;
3. a fix that does not apply on top of the fixes already selected (`git apply` on a copy) is **deferred**: it
   was proven on the current code, so it is generated and proven again once the conflicting merge request is
   merged, never rebased blindly.

The description holds only what was measured: the findings resolved (kind, endpoint, severity, evidence), the
change (generator, files), the proof (checks, statements and SQL time per request before / after for every
replayed endpoint, plans for an index), review notes (schema or configuration changed, LLM-written, the proof
covers the replayed requests only) and the related fixes. SQL appears with placeholders, never data values.

On the demo (fixes of `FixIT`): 3 merge requests (`lazy-book-publisher`, `index-review-reviewer-name`, trap 1's
LLM fix); trap 6's fix is redundant with trap 1's (same findings resolved); the LLM fixes of traps 3 and 5 are
deferred: they change the same lines of `BookRepository` / `AuthorRepository` as trap 1's.

### Regression tests (proven red / green)

Every merge request adds a regression test to the application, so that the problem cannot come back unnoticed.
Claude writes it (`mr --llm claude`, the default) from the fix, its proof and the application's files (its existing
tests first); it is kept only if Maven (`mvnw test -Dtest=<class>`, the application's own test setup) shows it
**fails on an assertion on the current code** (a compilation error, an exception or a skip is a false red) and
**passes with the fix**. Otherwise it is generated again with the reasons (`--test-retries`, 2), and a merge request
whose test cannot be proven says why. The test:

- calls the application over HTTP and creates its own small data set with SQL: it compiles with and without the fix;
- for a JPA problem, asserts the SQL statements of one request (Hibernate statistics), at most what the fixed code
  runs, fewer than the current code; for a missing index, asserts the plan matches the column through an index
  (`enable_seqscan = off`);
- does not snapshot the JSON: the prover already proved it identical on the real data.

The patch of the merge request is the fix plus the test; its description shows the red message and the green run.

```bash
make mr-local            # fixes + regression tests (Claude, Docker) -> target/mr
make mr-local LLM=off    # merge requests without tests, no API call
```

On the demo, the three tests were proven at the first attempt (~10k output tokens): trap 2 `GET /authors/with-books`
"should run at most 2 SQL statements, but ran 6"; trap 4 plan `Seq Scan on review ... Filter: reviewer_name` instead
of an `Index Cond`; trap 1 "GET /authors with 4 authors ran 5 SQL statements: expected at most 2". They are frozen in
`analyzer/src/test/resources/regression-tests` and `FixIT` (`make verify`, no API call) proves them red / green
again; `make llm-it` (`LlmTestIT`) asks Claude for new ones.

### Publishing on GitHub

`publish` opens the merge requests `mr` wrote, once they have been read: one branch `flairquery/<fix>` and one pull
request per selected fix, labelled `flairquery`, never merged.

```bash
export GITHUB_TOKEN=...   # fine-grained token on the target repository: Pull requests + Contents, read and write
make mr-publish GITHUB_REPO=owner/name [BASE=main] [TARGET_DIR=.] [DRAFT=true]
```

- The branch is made with git in a fresh clone: the base branch as it is on GitHub, the patch applied (the source
  application directory, `demo-app/`, replaced by `TARGET_DIR`), one commit by `FlairQuery <flairquery@invalid>`
  (`--author`). The token reaches git through its environment (an HTTP header), never the URL or the command line.
- The pull request is opened through the REST API (`--api` for GitHub Enterprise); its description is the one of
  the dry run.
- Running it again is safe: an open pull request gets a push only if its code changed and an update only if its
  title or description changed (else nothing at all); a closed one (a reviewer said no) or a merged one is left
  alone, never reopened; a patch that no longer applies on the base is skipped with the reason, to be proven
  again on the new code. Results in `target/mr/published.json`.

Unit-tested against a fake GitHub API and a local bare repository (`PublisherTest`); GitLab comes later behind
the same `Forge` interface.

### The demo's sandbox repository

The demo's pull requests cannot go to this repository (merging one would remove a trap from the demo). They go to
a public sandbox, `<you>/flairquery-demo`: a copy of `demo-app/` at its root with the Maven wrapper, a README saying
what it is (pull requests opened by FlairQuery, left open, never merged) and a CI running the demo's tests on every
pull request, so the regression test of each fix runs green on GitHub too.

```bash
make sandbox-init DRY_RUN=1   # assemble target/sandbox only (nothing leaves the machine)
make sandbox-init             # create it if missing (public, issues and wiki off) and push main = demo-app
make fix-local && make mr-local && make sandbox-publish   # fixes, merge requests + tests, pull requests
```

`sandbox-init` adds a commit to `main` only when `demo-app/` changed; `sandbox-publish` uses the GitHub CLI's token
(`gh auth token`) unless `GITHUB_TOKEN` is set. Checked locally: the assembled sandbox builds and passes its tests
standalone (`mvnw verify`), and the three demo merge requests (fix + regression test) apply on it.

### Trap scorecard: proposed as merge requests

On the demo app, `mr` ends with the phase 5 scorecard (also in `target/mr/scorecard.md`): a trap is PROPOSED
when a selected merge request resolves its finding (its own fix, or another one resolving it too), DEFERRED when
only a deferred fix does. `FixIT` (`make verify`, no API call) runs `mr` on the fixes it has just proven, with the
frozen regression tests proven red / green again by Maven, and asserts (names shortened):

```
trap scorecard (phase 5): 4/6 traps proposed as merge requests (3 merge requests, 3 with a regression test proven red then green), 2 deferred
  1  PROPOSED      N+1 authors -> books                   flairquery/llm-trap1-... (its own fix) test red -> green (AuthorsListQueriesRegressionTest): [GET /authors with 4 authors ran 5 SQL statements: expected at most 2 ...
  2  PROPOSED      @ManyToOne EAGER publisher             flairquery/lazy-book-publisher (its own fix) test red -> green (BookPublisherLazyRegressionTest): [GET /authors/with-books should run at most 2 SQL statements (JOIN FETCH query + count), but ran 6 ...
  3  DEFERRED      Over-fetching (book description)       llm-trap3-...: changes the same lines as llm-trap1-... (BookRepository.java)
  4  PROPOSED      Missing index on review.reviewer_name  flairquery/index-review-reviewer-name (its own fix) test red -> green (ReviewSearchReviewerIndexRegressionTest): [Missing index on review.reviewer_name ...
  5  DEFERRED      JOIN FETCH + pagination                llm-trap5-...: changes the same lines as llm-trap1-... (AuthorRepository.java, BookRepository.java, AuthorService.java, AuthorController.java)
  6  PROPOSED      open-in-view                           flairquery/llm-trap1-... (resolved by this merge request too; its own fix llm-trap6-... REDUNDANT) test red -> green (AuthorsListQueriesRegressionTest)
  7  OUT_OF_SCOPE  Sort spilling to disk                  keyset pagination changes the API; work_mem is phase 6
  W  CLEAN         Witness GET /publishers/{id}           no merge request targets it
```

Traps 3 and 5 are not lost: their fixes were proven on the current code but change the same lines as trap 1's,
so they are generated and proven again once that merge request is merged, never rebased blindly.

## Static EAGER analysis (`lint`)

`lint` reads an application's source tree, without compiling or running it, and lists the to-one associations
left EAGER (`@ManyToOne` / `@OneToOne` without `fetch`, the JPA default, or with `fetch = FetchType.EAGER`).
For each one it answers whether the application reads it:

| Verdict | Meaning | Candidate fix |
|---|---|---|
| `NEVER_READ` | no call to its getter anywhere in the main sources, no reflection reaching it | `fetch = FetchType.LAZY` |
| `READ` | its getter is called (`b.getPublisher()`, `Book::getPublisher`), or the entity navigates the field itself | `LAZY` + `JOIN FETCH` / `@EntityGraph` / `@BatchSize` where it is read, or keep EAGER: chosen from the runtime profile |
| `UNDETERMINED` | no call, but it can be read by reflection: the entity (or one reaching it through its associations, `@JsonIgnore` respected) returned by a `@RestController` and serialized by Jackson; a reflection mapper (ModelMapper, `BeanUtils.copyProperties`, MapStruct, `ObjectMapper.convertValue`) in a file naming such an entity; a Lombok `@Data` / `@ToString` / `@EqualsAndHashCode` including the field | the runtime profile tells |

```bash
make lint                                  # demo-app -> target/lint/lint.json
make lint SOURCE=../my-app FAIL_ON=never-read   # exits 1 when an association is never read (CI)
```

```
NEVER_READ   Book.publisher               @ManyToOne EAGER by JPA default  src/main/java/io/github/anthonydeseille/flairquery/demo/domain/Book.java:41
    -> fetch = FetchType.LAZY
4 entities, 1 association(s) left EAGER: 1 never read, 0 read, 0 undetermined -> target/lint/lint.json
```

The static analysis is the main EAGER detector: usage is visible in the code, before any deployment. The agent's
`USELESS_EAGER` stays: it gives how often and at what cost an association is read per endpoint, which picks the
fix of a `READ` association and settles the `UNDETERMINED` ones; the prover decides between candidates (`LAZY`
applies to the whole application, so every endpoint reading the association is replayed). Getters are matched by
name, then the calls whose receiver is known to be another class are dropped (`path.getParent()` is not a read of
`Section.parent`); a receiver of unknown type counts as a read (a missed EAGER, never a wrong `LAZY`), and the
other classes declaring the getter are then listed. On the demo app the only
association reported is trap 2, `Book.publisher`, never read (`EagerLintTest`); `Book.author` and `Review.book`
are already `LAZY`.

### On a pull request

`lint --base DIR` lints the change's base too and reports only what the change does, never the existing debt:

| Change | Level | Annotated on |
|---|---|---|
| `NEW`: new association left EAGER | warning when never read, notice otherwise | its declaration |
| `NO_LONGER_READ`: read (or undetermined) before, never read after | warning | its declaration, even untouched: the change removed the last call |
| `NOW_READ`: never read (or undetermined) before, read after | notice (EAGER loads it on every query of the entity; a `JOIN FETCH` where it is read may be better) | the new call |
| `NOW_UNDETERMINED`: e.g. the entity now returned by a controller | notice | the new controller method or mapper |
| `NO_LONGER_EAGER`: made `LAZY` or removed | notice | — |

Each change names the endpoints that load the association after the change and whether they read it, and
those on which the change turned it from read to never read (computed as with `--endpoint`, below):

```
WARNING NO_LONGER_READ    Book.publisher (@ManyToOne left EAGER (JPA default)) is no longer read: read before this change, at BookService.java:3 -> fetch = FetchType.LAZY
                          Endpoints: never read on GET /books, GET /books/{id}. Changed by this change: GET /books/{id} read -> never read.
```

The composite action [`.github/actions/lint`](.github/actions/lint/action.yml) builds the analyzer, checks out
the pull request's base in a worktree and prints the changes as GitHub annotations on the pull request's files,
plus a job summary. Warnings only, unless `fail-on: never-read`:

```yaml
on: pull_request
jobs:
  lint:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: anthonydeseille/flairquery/.github/actions/lint@main
        with:
          source: .            # application directory in the repository
          fail-on: none        # or never-read
```

FlairQuery's own CI runs it on `demo-app` for every pull request. Locally, against a git ref (working tree
included):

```bash
make lint BASE=main          # e.g. a new @ManyToOne never read:
WARNING NEW               Review.reviewer: new @ManyToOne left EAGER (JPA default), never read -> fetch = FetchType.LAZY  (demo-app/src/main/java/.../Review.java:27)
```

### On an endpoint

`LAZY` applies to the whole application, so the fix depends on which endpoints read the association. `--endpoint`
follows the calls from the Spring controller method through services, mappers and constructors down to the
repositories, and answers for that endpoint: the entities it loads (a DTO projection loads none), its EAGER
associations, read or not, and how the other endpoints use them. Nothing to run, about one second on the demo.

```bash
make lint ENDPOINT="GET /books"                              # or a concrete path, or all
make lint ENDPOINT="GET /books" AGENT=http://localhost:9464  # + the reads measured by the running application's agent
```

```
GET /books  src/main/java/.../web/BookController.java:27
    loads Book  (BookRepository.findPage) at src/main/java/.../service/BookService.java:23
    loads Publisher  (Book.publisher, EAGER) at src/main/java/.../service/BookService.java:23
  NEVER_READ   Book.publisher, EAGER
    measured: read on 0 % of the Book loaded, 44.0 Publisher per request
    elsewhere, never read: GET /authors, GET /authors/with-books, GET /books/titles
    -> fetch = FetchType.LAZY
```

With the agent, the measured read ratio picks the candidate fix of a read association: under 20 %, `LAZY` alone;
from 80 %, `LAZY` + `JOIN FETCH` / `@EntityGraph` (or keep EAGER when it is loaded by id and no endpoint leaves it
unread); in between, `@BatchSize` compared with `JOIN FETCH`. The prover still decides. Output:
`target/lint/lint-endpoint.json`.

The class a method is called on comes from JavaParser's symbol solver, then from the declared types (elements of
collections, streams and `Optional` included: `books.findAll().stream().map(b -> ...)`);
when neither knows, the call is matched by name on the whole application and marked `(matched by name)`: this can
hide a useless EAGER, not invent one. `CP=` (jars, or the file written by `mvn dependency:build-classpath`) gives
the solver the dependencies and reduces those matches; the demo gives the same result without it.

## Collector (phase 2)

`flairquery-collector` periodically reads the observed PostgreSQL with the read-only `fq_reader` role
(`pg_stat_statements`, `pg_stat_statements_info`, `pg_stat_user_tables`), computes deltas between
snapshots and stores them in **its own database** (`fq-store`), never in the observed one.

- The first cycle is a baseline (no delta). A statement seen for the first time, an evicted and re-created
  entry, or a global `pg_stat_statements_reset()` never produces negative or invented values.
- The collector's own statements are excluded, its read transactions are read-only and always closed.
- **Exact attribution through `auto_explain`.** `pg_stat_statements` keeps one text (one tag) per
  `queryid`. The JSON server log, however, has one `auto_explain` entry per execution, each with its
  `query_id` **and its own `fq:` tag**. The collector reads it incrementally through SQL
  (`pg_ls_logdir`, `pg_read_binary_file`, read-only), so a statement run by three endpoints is split into
  three attributions with their execution counts. `attributionSource` says where endpoint/caller come from
  (`auto_explain`, or `pg_stat_statements` when the statement was not logged).
- The `query_id` field of a log line is **not** trusted: with pgjdbc inside an explicit transaction, a
  statement's plan is logged when its portal closes (at the next statement or at `COMMIT`), with the
  `query_id` of *that* statement (observed on PostgreSQL 16). Each entry is matched to its
  `pg_stat_statements` entry by normalized text (tag removed, literals as `?`) instead; the logged id only
  breaks ties.
- **No data value is stored.** auto_explain prints parameter values into plan expressions
  (`Filter: (reviewer_name = 'Alice …')`); the collector replaces every literal of the plan with `?` as soon
  as it reads it, before fingerprinting, summarizing or storing. The PostgreSQL server log itself still
  contains them, as with any `log_min_duration_statement` setting: protect it accordingly.
- **Plans**: distinct plan shapes per statement (fingerprint of the node tree, costs ignored) with a summary
  of sequential scans, scans that discard rows through a `Filter` (including an Index Scan used only for its
  order, as trap 4 does on profile M), sorts and limits.
- The first cycle skips the existing log content (consistent with the statistics baseline); a bounded
  amount of log is read per cycle (`FQ_COLLECTOR_LOG_MAX_MB`), the backlog is exposed as
  `fq_collector_log_lag_bytes`.
- **Value-free column statistics** (`pg_stats`), every 10 minutes, only for the tables seen in plans or
  sequential scans: `n_distinct`, `null_frac`, `correlation`, `avg_width`, plus the derived estimated
  distinct count and rows per value (how selective an equality filter is). `most_common_vals`,
  `histogram_bounds` and every other column holding data values are never read.
- **Marks and before/after comparison.** `POST /fq/collector/marks` runs a collection cycle immediately
  and names it, so activity before and after the mark falls into different snapshots.
  `/fq/collector/compare` then compares two periods per statement (calls, time, blocks, temp, plan shape
  changes, statements gone or new), per endpoint and in total. Values are **totals per period**: compare
  periods that ran the same traffic (one `make traffic-local` each). The marks endpoint is the only write
  of the API, and it writes into fq-store only.

```bash
make demo-local              # terminal 1: PostgreSQL + fq-store (Compose) + demo app with the agent
make collector-local         # terminal 2: collector on the host (INTERVAL=10 for a 10 s cycle)
make traffic-local           # terminal 3, then:
curl -s 'localhost:9465/fq/collector/queries?window=15m&order=time&limit=10' | jq
curl -s 'localhost:9465/fq/collector/endpoints?window=15m' | jq      # exact, per endpoint
curl -s 'localhost:9465/fq/collector/plans?queryid=<queryid>' | jq    # plan shapes of one statement
curl -s 'localhost:9465/fq/collector/tables?window=15m' | jq
curl -s 'localhost:9465/fq/collector/snapshots' | jq
curl -s 'localhost:9465/fq/collector/columns?table=review' | jq       # value-free pg_stats
```

**Infrastructure signals (phase 6).** On every cycle the collector also reads, read-only, the sizing signals
and stores them raw in fq-store (`fq_infra_sample`); `/fq/collector/infra?window=15m` summarizes them, facts
only (the findings are the analyzer's `size` command, step 2):

- **PostgreSQL**: memory and connection settings from `pg_settings` (`shared_buffers`, `work_mem`,
  `effective_cache_size`, `max_connections`, reserved connections... with their value in bytes, source and
  whether a restart is pending), `pg_stat_database` (temporary files and bytes written over the window, cache hit
  ratio) and the client connections of `pg_stat_activity` counted by role, application and state (peak over the
  window against `max_connections`); never a query text.
- **Kubernetes** (in a pod with a service account, `FQ_COLLECTOR_K8S=auto`): the pods of the collector's
  namespace (`FQ_COLLECTOR_K8S_SELECTOR`), per workload and container: requests and limits, restarts, last
  termination (`OOMKilled`), startup time (container start to Ready); and, through the API server proxy to each
  kubelet's cAdvisor, the CPU usage (p50 / p95 / max from counter rates), the CFS throttling ratio, the working
  set and RSS peaks. RBAC: `get, list` on the pods of the namespace and `get` on `nodes/proxy`, which reaches the
  whole kubelet API: acceptable on a local cluster, otherwise disable it with `FQ_COLLECTOR_K8S_CADVISOR=false`
  (requests, limits, restarts and OOMKilled are still read).
- **JVM** of every agent replica (the pods exposing the agent's named port, read on their pod IP; outside
  Kubernetes the agent of `FQ_COLLECTOR_AGENT_URL`): heap max against the container memory, `MaxRAMPercentage`,
  live set (heap used after GC), non-heap and metaspace, RSS, GC time ratio, peak threads, HikariCP pool size and
  peaks.

No Prometheus is needed. The infrastructure traps planted in the manifests are listed in
[TRAPS.md](demo-app/TRAPS.md#infrastructure-traps-phase-6).

```bash
kubectl -n fq-dev port-forward svc/fq-collector 9465 &
curl -s 'localhost:9465/fq/collector/infra?window=15m' | jq '.containers[] | {workload, container, requests, limits, cpu, memory, restarts, oomKilled}'
```

CPU usage and throttling are measured on the steady intervals (container Ready); the startup intervals are reported
apart (`startup`: the most throttled pod startup, and all pods together), so a JVM's startup burst is neither read as
steady usage nor as steady throttling. When the observed database refuses the collection cycle (e.g. `too many
clients`), the Kubernetes and JVM readings are stored anyway.

**Sizing findings (`size`, phase 6).** The analyzer's `size` command turns these measurements into findings,
deterministically (no LLM), each with its evidence, the configuration in place and a recommended one computed from
the measurements. Only long-lived workloads are sized (Deployment, StatefulSet, DaemonSet); a rule without enough
data (fewer than 4 steady CPU samples) stays silent. The recommendations are hypotheses until replayed on kind
(step 3).

| Rule | Flagged when | Recommendation |
|---|---|---|
| `JVM_HEAP_TOO_LARGE` | heap max + native memory (non-heap peak + 1 MiB per thread + 64 MiB) > memory limit, or OOMKilled | `MaxRAMPercentage` = (limit - native x 1.25) / limit, rounded down to 5 %, if the heap still holds 2 x the live set; otherwise a limit raised to fit both |
| `REQUESTS_BELOW_USAGE` | CPU request < 0.5 x steady p95, or memory request < 0.8 x working-set peak | CPU request = p95 (25m steps); memory request = peak x 1.15 (32Mi steps, at most the limit) |
| `CPU_THROTTLED` | steady throttling >= 10 % of the CFS periods (100+) with a p95 usage >= 50 % of the limit (a mostly idle container whose bursts exhaust single 100 ms periods is not a CPU shortage), or the most throttled pod startup >= 50 % for a startup of 30 s+ | limit doubled (at least 1.5 x p95, 250m steps): a throttled container's real demand is unknown, the replay decides |
| `WORK_MEM_SPILLS` | temporary files written in the window | `work_mem` = biggest spill per execution x 2 (power of two), within (PostgreSQL limit - shared_buffers - 64 MiB) / (peak connections x 2); `ALTER ROLE ... SET work_mem`, no restart |
| `SHARED_BUFFERS_SMALL` | shared_buffers < 15 % of the PostgreSQL limit and cache hit ratio < 95 % | shared_buffers 25 %, effective_cache_size 75 % of the limit (restart: human review only) |
| `POOL_EXCEEDS_CONNECTIONS` | sum of the pools of the pods of the latest reading (each pod's own pool; a pod not read, starting or crashing, counted with the largest), plus the pods a rolling update adds (default `maxSurge`: 25 % rounded up), > max_connections - reserved - other clients' peak - 3 | pool per replica = what is left / (replicas + the extra pods) |

```bash
make size WINDOW=30m          # from the cluster's collector (port-forward) -> target/size
make size-local WINDOW=30m    # from the local collector (PostgreSQL and JVM only)
```

`target/size/findings.json` holds the findings, `infra.json` the measurements they rest on, `scorecard.md` the
infrastructure trap scorecard ([TRAPS.md](demo-app/TRAPS.md#infrastructure-traps-phase-6)).

**Proving a recommendation (`prove-infra`, phase 6).** Every recommendation is replayed on kind before it can become
a merge request. The overlay being sized is rendered and moved into the throwaway namespace `fq-prove` (its PVCs
too, so the data survives the cold restarts; the cluster role and its binding get a per-namespace name, so another
namespace's are never taken over),
the corpus is loaded once, then each phase stops the application workloads (every Deployment but the collector and
its store), starts them cold (the database first, Ready before the applications, so that their startup never
includes waiting for it) and plays the same load, timed per request (one warm-up round, then `PROVE_ROUNDS`, 60 by
default: the CPU rules need 4 steady samples and the kubelet refreshes its counters every 10-15 s):

1. **baseline**: the overlay as is; its measurements are sized again, and these findings are the ones proven;
2. **control**: the baseline again; its drift from the first one (startups, steady throttling, p95 per path) is the
   replay's own noise, reported and used to judge the latencies;
3. **one phase per finding**, in a fixed order (CPU throttling first: a starved CPU distorts every other measurement;
   then pools, heap, `work_mem`, `shared_buffers`; the requests last, as they follow the usage after the other
   changes): the overlay, plus every patch accepted so far, plus the finding's Kustomize strategic-merge patch
   (`-XX:MaxRAMPercentage` in the variable that sets it, `resources`, PostgreSQL `-c name=value` arguments, the
   pool-size variable). The patch is computed on, and judged against, the latest accepted measurement: an accepted
   patch makes its phase the new reference, so the patches are proven together, as they would be merged (a smaller
   heap only holds with enough CPU for the GC). A finding no longer reported on the reference is inconclusive.

For a pool finding, the baseline and the candidate end, once measured, with a **rolling update under load**: on a cold
start the pools fill without harm, the trap bites when old and new pods overlap, as at every deployment.

A patch is accepted only when its finding is gone, every restarted workload rolled out (all replicas Ready, no
restart, no OOMKill), no request failed (a refused connection fails one), no request path's p95 got worse by more
than 25 % + 50 ms (an increase beyond it but within what the same path drifted between the two plays of the baseline is
reported as inconclusive, not held against the patch), no startup got slower by more than 20 % + 5 s, no new sizing finding appeared on a restarted workload
(a CPU rule silent on the reference for lack of samples is not counted as new; the collector and its store run
differently in a replay, every 10 s, and are not compared), and, rule by rule, the rolling update completes with no connection refused by
PostgreSQL (SQLSTATE 53300 in its log) and no HTTP 5xx (`POOL_EXCEEDS_CONNECTIONS`; a request left unanswered by a pod
being stopped is reported, not judged),
the container is throttled less (`CPU_THROTTLED`: the steady ratio down by more than 5 points or a clearly faster
startup, and the steady ratio not up by more than 5; a JVM startup takes whatever CPU it is given, so its throttling
ratio stays near 100 % whatever the limit and is reported, not judged; when it stays throttled, the next recommendation, computed on the improved measurement, is then tried on top, up to
3 steps, while each step is accepted) or the spilling statement writes no temporary block at all
(`WORK_MEM_SPILLS`: a work_mem the memory budget caps below the need is rejected, the code fix is the remedy). A
finding that does not show up in the baseline is inconclusive; one on the collector or its store is skipped.

```bash
make image-fixed                             # the demo with the code fixes of target/mr (flairquery/demo-app:fixed)
make prove-infra OVERLAY=dev FIXED=1         # ~40 min -> target/infra-proofs/dev, measured on that image
make prove-infra OVERLAY=pool-overflow FIXED=1 FINDING=pool-exceeds-connections-postgres-deployment-postgres
```

Sizing is proven **after the code fixes**, never for waste: `image-fixed` builds the demo app as committed plus the code
fixes `mr` selected, and `FIXED=1` replays the overlay with that image (`--image FROM=TO --code-fixes ...`); the
report names the fixes it contains. Each load phase lasts at least 120 s (`--min-load`): a fast application would
otherwise end it before the kubelet has refreshed its CPU counters 4 times, and the CPU rules would stay silent for
lack of data, which is reported as "not measurable", never as resolved.

`target/infra-proofs/<overlay>/` holds the patches (`patches/`), the overlays replayed (`overlays/`, and
`overlays/accepted`: every accepted patch), every phase's measurements, `report.json` (each check with its figures)
and `proofs.md`. A patch the API server refuses (a request above its limit) is rejected. The namespace is deleted at the end, even
on failure or interruption (`KEEP=1` keeps it). On macOS the target runs under `caffeinate -i`: a host that goes to
idle sleep freezes the cluster VM, and the startups measured then took 6 to 12 minutes. A baseline whose requests fail although every workload rolled out
stops the replay: the environment is broken, nothing could be proven.

**Merge requests of the proven sizing (`mr-infra`, phase 6).** One merge request per overlay, not per patch: the
patches were proven stacked, each measured with the previous ones applied (a smaller heap was rejected without the
larger CPU limit), so only the whole stack is proven. It adds a Kustomize component next to the overlay
(`<overlay>/flairquery-sizing/`, the patches in their proving order) and one `components:` line to the overlay;
nothing existing is rewritten.

```bash
make mr-infra OVERLAY=dev        # dry run -> target/mr-infra/dev/index.json, infra-dev/description.md + .patch
make mr-publish GITHUB_REPO=owner/name MR_DIR=target/mr-infra/dev   # or sandbox-publish, as for the code fixes
```

- written only when the changed overlay renders exactly the manifests proven (`accepted-rendered.yaml`, saved by
  `prove-infra`): an overlay changed since the replay is NOT_PROVEN, to be replayed;
- DEFERRED while code fixes selected by `mr` (`target/mr/index.json`) were not in the image measured;
- the description holds the findings, every patch with its checks, the p95 per request without any change and with
  all of them next to the replay's own noise, the patches not included and why, and review notes (PostgreSQL
  restarted, rolling update of a pool change, higher requests, overlays built on this one);
- published by `publish` like the code fixes (branch `flairquery/infra-<overlay>`); the sandbox now holds
  `deploy/k8s` and `deploy/postgres`, and its CI renders every overlay.

**Infrastructure trap scorecard (phase 6).** `make mr-infra` ends with the scorecard of every overlay's merge
request (`make infra-scorecard` alone; also in `target/mr-infra/scorecard.md`): a trap is PROPOSED when a patch of
its finding, accepted by the replay, is part of a selected merge request (or when the finding is gone once the
other patches of that merge request are applied), DEFERRED with its merge request, NOT_PROPOSED otherwise. A
finding reported by only one of the replay's two baseline runs (the control) is intermittent, never a trap
triggered. The findings that are not numbered traps follow, with their verdict:

```
I1       PROPOSED      flairquery/infra-dev: demo-app: JAVA_TOOL_OPTIONS -XX:MaxRAMPercentage=55 (dev)
I2       PROPOSED      flairquery/infra-dev: demo-app/demo-app: requests cpu 25m -> 650m, memory 64Mi -> 512Mi (dev)
I3       PROPOSED      flairquery/infra-dev: demo-app/demo-app: limits cpu 500m -> 1, then demo-app/demo-app: limits cpu 1 -> 2 (dev)
I4       PROPOSED      flairquery/infra-dev: postgres: PostgreSQL work_mem=32MB (dev)
I5       NOT_TRIGGERED not reported by the replays (on profile S the data fit in shared_buffers; visible on profile M); reported by one of the two baseline runs only on pool-overflow (intermittent)
I6       PROPOSED      flairquery/infra-pool-overflow: demo-app: HIKARI_MAX_POOL 20 -> 10 (connections per replica) (pool-overflow)
witness  CLEAN         never patched, never reported
phase 6: 5/5 infrastructure traps proposed in 2 merge request(s), witness clean
```

The replays behind it are frozen in `analyzer/src/test/resources/size/replays`, and `InfraMrScorecardTest` (in
`make test`) asserts this scorecard from them, with no cluster.

Measuring a fix (here trap 4, the missing index on `review.reviewer_name`):

```bash
make mark NAME=before            # runs a cycle now and names it
make traffic-local
make mark NAME=fix
docker compose -f deploy/local/compose.yaml exec postgres psql -U flairquery -d flairquery \
  -c 'CREATE INDEX CONCURRENTLY review_reviewer_name ON review (reviewer_name)'
make traffic-local
make mark NAME=after
make compare BEFORE=before AFTER=fix     # period "before" = before..fix, "after" = fix..after
```

Trap scorecard of the demo app, from the collector API only (see [TRAPS.md](demo-app/TRAPS.md)):

```bash
make traffic-local && make scorecard-local
```

```
  ok        1  DETECTED  (expected DETECTED)  N+1 authors -> books
                20.0 book queries per authors page, caller AuthorController#toDto:47
  ok        2  DETECTED  (expected DETECTED)  @ManyToOne EAGER publisher
                publisher loaded one by one (40185 lookups) on 3 endpoints: GET /authors/with-books, GET /books, GET /books/titles; 49.0 per GET /books page
  ...
  ok        4  DETECTED  (expected DETECTED)  Missing index on review.reviewer_name
                Index Scan on review_pkey discarding rows through Filter ((reviewer_name)::text = (?)::text), mean 317.378 ms; column selective: ~61 rows per value out of 3000003
  ...
  ok  witness  CLEAN     (expected CLEAN   )  Witness GET /publishers/{id}
                Index Scan, mean 0.021 ms, never flagged

  phase 2: 4/7 traps detected, 3 partial, witness clean; 0 below expectation
```

A period is a mark name (from that mark to the next one, or now) or an explicit range
`<from>..<to>` whose bounds are mark names, ISO-8601 instants or `now`, e.g.
`compare?before=2026-11-23T14:00:00Z..before&after=fix..now`.

`window` accepts `90s`, `15m`, `2h`, `1d`; `order` accepts `time`, `calls`, `mean`, `temp`, `reads`.
If your local PostgreSQL volume predates phase 2, run `make db-restart-local` once (JSON log
configuration) — `make collector-local` re-applies the `fq_reader` grants itself.

| Variable | Default | Purpose |
|---|---|---|
| `FQ_COLLECTOR_TARGET_URL` | *(required)* | JDBC URL of the observed database |
| `FQ_COLLECTOR_TARGET_USER` / `_PASSWORD` | `fq_reader` | read-only role |
| `FQ_COLLECTOR_TARGET_NAME` | host:port | target label |
| `FQ_COLLECTOR_STORE_URL` | *(required)* | JDBC URL of fq-store |
| `FQ_COLLECTOR_STORE_USER` / `_PASSWORD` | `fqstore` | fq-store credentials |
| `FQ_COLLECTOR_INTERVAL` | `30` | seconds between cycles |
| `FQ_COLLECTOR_RETENTION_HOURS` | `72` | snapshots older than this are purged |
| `FQ_COLLECTOR_HTTP_PORT` | `9465` | HTTP API and `/metrics` |
| `FQ_COLLECTOR_PLANS` | `true` | read auto_explain plans from the JSON server log |
| `FQ_COLLECTOR_LOG_MAX_MB` | `16` | maximum log read per cycle, in 4 MB chunks (the rest is read next cycles; the backlog is `fq_collector_log_lag_bytes`); the plans of a cycle stay in memory until it is stored, so keep it well below the collector's heap |
| `FQ_COLLECTOR_COLUMN_STATS_MINUTES` | `10` | minutes between `pg_stats` reads (`0`: disabled) |
| `FQ_COLLECTOR_AGENT_URL` | *(none)* | agent of the observed service (`http://demo-app:9464`): HTTP request counts per endpoint, so comparisons are also given per request; outside Kubernetes, also its JVM signals |
| `FQ_COLLECTOR_K8S` | `auto` | read the Kubernetes API (`auto`: when running in a pod with a service account; `true`, `false`) |
| `FQ_COLLECTOR_K8S_NAMESPACE` | own namespace | namespace of the pods read |
| `FQ_COLLECTOR_K8S_SELECTOR` | *(none: every pod)* | label selector of the pods read (`app.kubernetes.io/part-of=flairquery`) |
| `FQ_COLLECTOR_K8S_CADVISOR` | `true` | read CPU usage, throttling and memory from the kubelets' cAdvisor (needs `get` on `nodes/proxy`) |
| `FQ_COLLECTOR_AGENT_PORT_NAME` | `fq-metrics` | container port name of the agent: its JVM signals are read on every replica's pod IP |

### PostgreSQL settings and their cost

- **`log_destination = jsonlog` + `logging_collector = on`**: the server log goes to files in
  `$PGDATA/log` (hourly files, truncated on rotation, so at most 24 files), not to stderr.
  `kubectl logs deploy/postgres` / `docker compose logs postgres` therefore only show the startup lines;
  read the log with `kubectl exec deploy/postgres -- tail -f /var/lib/postgresql/data/pgdata/log/postgresql-$(date -u +%H).json`
  (or through the collector, which is the point).
- **Volume**: with `auto_explain.log_min_duration = 0` every execution is logged with its plan. Profile M,
  one round of `make traffic-local`: about **9 MB** of log. Bulk loads must disable it for their session
  (`load.sh` does, see Known limitations).
- **Production**: set `auto_explain.log_min_duration` to around `200ms` (and keep `log_analyze = off`,
  `log_timing` irrelevant then). Exact attribution then covers the slow executions only; the others fall
  back to the first tag seen in `pg_stat_statements` (`attributionSource: pg_stat_statements`). The log
  contains parameter values (as any statement log): restrict access to it. The collector never copies them.
- **Overhead on the database**: one read-only transaction per cycle on statistics views, `pg_stats` every
  10 minutes, and log reads bounded by `FQ_COLLECTOR_LOG_MAX_MB`; never an application table.

## Kubernetes (kind) and K9s plugin

### Requirements

Docker with **at least 4 CPUs and 6 GB of RAM** for the VM (`colima start --cpu 4 --memory 6`), `jq`,
Python 3. `make tools` downloads pinned `kind` and `kubectl` release binaries into `.tools/bin/`
(checksums verified, no sudo, no Homebrew needed); the Makefile uses `.tools/bin` first and falls back to
the `PATH`. Every `kubectl` call of the Makefile
is pinned to the `kind-flairquery` context, never to your current context.

### Deploy

```bash
make cluster                 # kind cluster "flairquery" (CLUSTER_TOOL=k3d also supported)
make build                   # jars + images (agent, demo-app, collector, tools) loaded into the cluster
make deploy                  # OVERLAY=dev (default) | e2e | pool-overflow, waits for readiness
make seed PROFILE=M          # corpus Job (COPY); FORCE=1 to reload
make load ROUNDS=5           # traffic Job on every demo endpoint
make scorecard               # trap scorecard from the collector of the namespace
make collector-port-forward  # collector on localhost:9465 (make mark / compare / scorecard-local)
make status                  # pods, services, PVC, jobs
make undeploy                # deletes the namespace (and its data)
make clean                   # deletes the cluster and the FlairQuery images
```

| Overlay | Namespace | Storage | Purpose |
|---|---|---|---|
| `dev` | `fq-dev` | PVC (persistent) | manual testing with K9s |
| `e2e` | `fq-e2e` | `emptyDir` (ephemeral) | `make e2e` |
| `pool-overflow` | `fq-dev` | PVC | phase 6 target: 3 replicas × Hikari 20 = 60 > `max_connections` 50 (needs ~1.5 GB more RAM) |

What gets deployed (`deploy/k8s/base`), every object labelled `app.kubernetes.io/part-of: flairquery`:

- **PostgreSQL 16** with `pg_stat_statements` and `auto_explain` preloaded (`log_min_duration = 0`), same
  configuration as the local Compose environment (`deploy/postgres`). `shared_buffers=32MB`,
  `work_mem=64kB` and `max_connections=50` are deliberately small (phase 6 targets).
- **Demo app** whose image knows nothing about FlairQuery. The agent is injected at deploy time: the
  `fq-agent` initContainer copies the jar into an `emptyDir` mounted at `/fq`, and
  `JAVA_TOOL_OPTIONS=-javaagent:/fq/agent.jar` loads it (phase 7 replaces this with an admission webhook).
  Prometheus annotations: `prometheus.io/scrape: "true"`, `prometheus.io/port: "9464"`,
  `prometheus.io/path: /metrics`.
- **Deliberately mis-sized resources** (phase 6 targets): requests far below real usage (`25m` /
  `64Mi`), tight CPU limit (`500m`, slow startup through throttling), `MaxRAMPercentage=80` too high
  for a `768Mi` limit.
- **fq-store** (plain PostgreSQL 16) and the **collector** (`fq-collector`, port 9465, one replica:
  two would store every delta twice), reading PostgreSQL as `fq_reader`. `make deploy` re-applies the
  idempotent `fq_reader` grants (`make db-grants`), needed on a volume created before phase 2.
  The e2e overlay sets a 10 s cycle.
- **Jobs** (`deploy/k8s/jobs`): `fq-seed` (corpus through `COPY`, waits for the Liquibase schema) and
  `fq-load` (traffic), both on the `flairquery/tools` image.

### End-to-end test

```bash
make e2e                      # full run: images + profile M (~5 min of test after the build)
E2E_PROFILE=S make e2e        # profile S (~100 s)
E2E_SKIP_BUILD=1 make e2e     # reuse the images already loaded in the cluster
E2E_KEEP=1 make e2e           # keep the namespace for investigation
```

`scripts/e2e.sh` creates the ephemeral `fq-e2e` namespace, deploys the `e2e` overlay, loads the corpus,
waits for the pods to be Ready, resets `pg_stat_statements`, generates traffic, then checks:

| Assertion | Source |
|---|---|
| SQL statements listed with endpoint and caller; authors N+1 attributed to `AuthorController#toDto` | `/fq/top` |
| N+1 detected on `GET /authors` (20 queries per request) and on the EAGER publisher of `GET /books` | `/fq/nplusone` |
| witness `GET /publishers/{id}` never flagged, exactly 1 query per request | `/fq/nplusone`, `/fq/endpoints` |
| `fq_queries_count` exposed, agent active, zero internal error | `/metrics` |
| `fq:`-tagged statements present, witness tag with its caller | `pg_stat_statements` |
| trap 7 spills to disk (`temp_blks_written > 0`) | `pg_stat_statements` |
| generated corpus complete, prolific author has exactly 5,000 books | database vs `generate.py --expect` |
| collector: mark set right after the traffic (cycle on demand), no failed cycle, log fully read, connected as `fq_reader` only | collector API, `/metrics`, `pg_stat_activity` |
| **trap scorecard**: every trap reaches its phase 2 level, the witness is never flagged | `scripts/scorecard.py` on the collector API |

The scorecard is also written to `target/e2e-scorecard.md` and, in GitHub Actions, to the job summary.

The namespace is **always** deleted at the end, even on failure or Ctrl-C (`trap`); on failure, pods,
application logs and seed logs are printed first. Assertions rely on the generated, deterministic part of
the corpus only, never on the Open Library extract.

CI: `.github/workflows/e2e.yml` runs `make tools` + `make e2e` (profile M) on every pull request, and on
demand (`workflow_dispatch`, profile M or S).

### K9s plugin

```bash
make k9s-plugin     # writes the K9s plugins.yaml (refuses to overwrite a non-FlairQuery file)
k9s --context kind-flairquery -n fq-dev
```

On the **pods** view, select the demo app pod:

| Shortcut | View |
|---|---|
| `Shift-Q` | top SQL statements by total time (`/fq/top`): endpoint, caller, calls, timings |
| `Shift-W` | findings (`/fq/findings`: severity, cause, caller, kind of fix), then the N+1 warnings (`/fq/nplusone`) |
| `Shift-E` | per-endpoint summary (`/fq/endpoints`) |

(`Shift-T` and `Shift-N` are already bound by K9s in the pods view: sort by restarts and by name.)

On the **collector pod** (`fq-collector-*`), the same shortcuts show the database side over the last hour
(`FQ_WINDOW`):

| Shortcut | View |
|---|---|
| `Shift-Q` | top statements by total time, each with its exact split per endpoint and caller |
| `Shift-W` | before/after comparison of the last two marks (needs two marks) |
| `Shift-E` | endpoints: executions, SQL time, heaviest statements |

```
 4. 419 ms total   40185 calls   mean 0.01 ms   read 290 blk   temp 0 blk
    24520    GET /authors/with-books  <-  AuthorService#withBooks:28
    15420    GET /books/titles  <-  BookService#titlesOfAuthor:29
    245      GET /books  <-  BookService#firstBooks:23
    sql: select p1_0.id,p1_0.country,p1_0.name from publisher p1_0 where p1_0.id=$1
```

The plugin runs `k9s/fq-view.sh`, which opens a temporary `kubectl port-forward` to the agent port (no
`curl` needed in the application image), renders the JSON with `jq`, pages it with `less` (`q` to go
back to K9s) and always closes the port-forward. The script also works on its own:

```bash
k9s/fq-view.sh nplusone <pod> fq-dev kind-flairquery
```

If you already have a `plugins.yaml`, copy the three entries of `k9s/plugins.yaml` into it and replace
`__FQ_VIEW__` with the absolute path of `k9s/fq-view.sh`.

Real output on fq-dev, profile M, after `make load ROUNDS=2`. `Shift-W`:

```
FlairQuery - N+1 detected (threshold: more than 5 identical statements per request)    app=demo-app

* GET /authors/with-books   up to 4904 queries/request   seen in 2 requests   11572 ms total
    caller: io.github.anthonydeseille.flairquery.demo.service.AuthorService#withBooks:28
    sql:    select p1_0.id,p1_0.country,p1_0.name from publisher p1_0 where p1_0.id=?

* GET /books/titles   up to 3084 queries/request   seen in 2 requests   8286 ms total
    caller: io.github.anthonydeseille.flairquery.demo.service.BookService#titlesOfAuthor:29
    sql:    select p1_0.id,p1_0.country,p1_0.name from publisher p1_0 where p1_0.id=?

* GET /books   up to 49 queries/request   seen in 2 requests   231 ms total
    caller: io.github.anthonydeseille.flairquery.demo.service.BookService#firstBooks:23
    sql:    select p1_0.id,p1_0.country,p1_0.name from publisher p1_0 where p1_0.id=?

* GET /authors   up to 20 queries/request   seen in 2 requests   245 ms total
    caller: io.github.anthonydeseille.flairquery.demo.web.AuthorController#toDto:47
    sql:    select b1_0.author_id,b1_0.id,b1_0.description,b1_0.isbn,b1_0.publication_year,p1_0.id,...
```

`Shift-E`:

```
REQUESTS  SQL/REQ   MAX  SQL ms     N+1  ENDPOINT
2         1         1    33407      0    GET /reviews/ranking
2         4906      4906 13023      2    GET /authors/with-books
2         3085      3085 8417       2    GET /books/titles
2         1         1    2437       0    GET /reviews/search
2         22        22   316        2    GET /authors
2         50        50   234        2    GET /books
2         1         1    1          0    GET /publishers/{id}
```

The witness (`GET /publishers/{id}`) stays at one query and is never flagged. The EAGER publisher (trap 2)
becomes a 4,900-query N+1 on `/authors/with-books` once the data is realistic.

### Agent startup overhead

ByteBuddy has to decide, for every class loaded by the application (~15,000 for the demo app), whether it
is a servlet or a JDBC implementation. Measured on kind with the demo app's `500m` CPU limit:

| Version | Without agent | With agent | Overhead |
|---|---|---|---|
| first implementation | 46.7 s | 69.9 s | +23 s (+50 %) |
| + type-pool cache | 47.3 s | 59.4 s | +12 s (+26 %) |
| + skip packages that cannot contain a target | 48.3 s | 54.5 s | **+6 s (+13 %)** |

Skipped packages: Spring (except `org.springframework.web` and `.jdbc`), Hibernate, Liquibase, Jackson,
logging, Tomcat internals, Kotlin… JDBC drivers, connection pools (HikariCP, commons-dbcp2, c3p0,
tomcat-jdbc) and `HttpServlet` are never skipped (guarded by a unit test). The type cache is cleared
every minute so that it never grows with the application's lifetime.

## Fail-safe guarantees

| Situation | Behaviour | Verified by |
|---|---|---|
| Exception (even an `Error`) inside the agent | never propagated; the original SQL is sent | unit + integration |
| More than 100 internal errors | circuit breaker: the agent becomes a no-op (`fq_agent_active 0`) | unit + integration |
| Initialization failure | the application starts normally, without instrumentation | integration |
| `FQ_ENABLED=false` | no transformation, no open port | unit + integration |
| HTTP port in use, JRE without `jdk.httpserver` | endpoints unavailable, application unchanged | unit |
| Application failing at startup | the JVM exits (every agent thread is a daemon) | integration |
| Memory | bounded structures; statements weakly referenced | unit |
| Dependency conflicts | shaded jar, only `io/github/anthonydeseille/flairquery/**` classes | integration |

## Known limitations

1. **`pg_stat_statements` keeps one text per `queryid`**, the first one seen: one tag, hence one endpoint
   and one caller per normalized statement on the database side. The phase 2 collector splits it exactly
   through `auto_explain` (one entry per execution); without auto_explain entries (e.g. below
   `log_min_duration` in production), the first tag seen remains the only attribution.
2. **ThreadLocal context**: asynchronous work (`@Async`, `CompletableFuture`, async servlets, WebFlux) is
   not attributed (`endpoint=none`). `javax.*` servlets (Spring Boot 2) are not instrumented.
3. **Statements executed before Spring handler mapping** (filters): the endpoint is the raw URI.
4. **`*` is not allowed in the tag**: `/actuator/health/**` shows up as `/actuator/health/__`.
5. **`prepareCall` is not tagged** (`{call …}` syntax).
6. **JDBC batches**: one `executeBatch` counts as one execution, whatever the number of rows.
7. **Server-side prepared statements (pgjdbc)**: each tag combination is a distinct SQL string, which
   fragments the driver's statement cache (`preparedStatementCacheQueries`).
8. **SQL normalization** is close to `pg_stat_statements` but not identical (text-based, not parse-tree
   based); phase 2 correlates through the tag, not through the text.
9. **JDK 24+**: ByteBuddy triggers a harmless `sun.misc.Unsafe` warning on stderr. ByteBuddy's
   multi-release entries are excluded from the jar: once relocated, they shadowed Hibernate's own ByteBuddy.
10. **`auto_explain` in dev** (`log_min_duration=0`) produces very large logs. Before the fix, one profile M
    load wrote 14 GB of server logs: seeding now disables `auto_explain` for its session, and the local
    container caps its logs.
11. **Before/after comparisons**: per request only when the collector reads the agent
    (`FQ_COLLECTOR_AGENT_URL`); otherwise totals per period, comparable for the same traffic only. One agent
    URL: with several replicas behind a Service, only the replica answering is counted.
12. **Collector: single target** (one database, one service); multi-service is planned
    ([ROADMAP](docs/ROADMAP.md)).
13. **JPA profile: Hibernate 6 and `jakarta.persistence` only** (Spring Boot 3). Hibernate 5 / `javax` are not
    supported (the hooks are not installed, the rest of the agent works).
14. **Attributes read are seen through getters**: a field read directly inside the entity (or through
    reflection) is not seen. With property access (`@Id` on a getter) Hibernate calls the getters itself:
    those entities are modelled but not tracked. Transactions are tracked through `@Transactional` and
    `TransactionTemplate` boundaries (propagation settings are not interpreted).
15. **Rows read are counted on result set classes whose name contains `ResultSet`** (`PgResultSet`,
    `HikariProxyResultSet`, `JdbcResultSet`, `ResultSetImpl`...): a name pre-filter that keeps startup cheap.
    A driver naming its result sets otherwise would not have its rows counted (everything else works).
16. **`lint` reads sources only**: a getter called on a value of unknown type counts as a read, a field read inside its entity
    is seen only when navigated (`publisher.getName()`, `getPublisher()`), not when passed as a value; Kotlin
    sources and XML mappings (`orm.xml`) are not read. Per endpoint, only Spring MVC controllers are entry points,
    and events, aspects, interceptors, listeners and reflective calls are not followed: an association read only
    there looks never read, which the prover's replay has to catch.

## License

FlairQuery is licensed under the [Apache License 2.0](LICENSE). The agent jar embeds Byte Buddy (Apache 2.0) and
ASM (BSD-3-Clause), whose licenses ship inside it (`META-INF/LICENSE`, `META-INF/NOTICE`, `META-INF/licenses/`).

## Data license

The Open Library extract is CC0. All other data is generated.
