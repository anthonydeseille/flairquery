# FlairQuery roadmap

## Phase 1 — Capture
Java agent, SQL tagging (endpoint + caller), N+1 detection, metrics, demo on kind, K9s plugin.

## Phase 2 — PostgreSQL collector (done, single service)
- Periodic reads of `pg_stat_statements`, `auto_explain`, `pg_stat_user_tables`, `pg_stats`
- Correlation through the `fq:` tag → endpoint + caller
- History storage (snapshots) to measure before/after gains

Delivered: snapshots and deltas in a dedicated fq-store; exact per-execution attribution from the
`auto_explain` JSON log (matched to `pg_stat_statements` by text, since the logged `query_id` is the next
statement's inside explicit transactions); plan shapes with values masked; value-free `pg_stats`; marks
and before/after comparison; trap scorecard in the e2e (4/7 detected, 3 partial, witness clean).
Inputs for phase 3: the per-endpoint statements and their callers, plans and filtered scans, column
selectivity.

### Multi-service evolution (after phase 2)
Phase 2 targets a single service. Planned evolution for microservices:
- `pg_stat_statements` is instance-wide and keyed by (role, database, `queryid`, toplevel):
  with **one PostgreSQL role per service**, identical SQL from two services stays in two entries
  (exact attribution); a shared role merges them under the first tag seen.
- Collector with several targets (instances / databases); storage already keyed by
  (instance, database, role, service, `queryid`).
- Detect a role shared by several `app=` values and `FQ_APP_NAME` collisions, and warn.
- Service as a first-class dimension in the API, the K9s views and the trap scorecard.
- Cross-service call chains (service A calls B, which runs the N+1) need distributed tracing
  (propagated trace id); out of scope until then.

## Phase 3 — Per-endpoint profile (done)
- Per endpoint: number of statements, SQL time, rows returned, entities loaded vs used
- Useless EAGER detection:
  - static: scan of mappings (`@ManyToOne` / `@OneToOne` EAGER by default)
  - dynamic: instrumentation of association getters → association loaded but never read
- Over-fetching detection (full entities loaded vs serialized fields)
- Detection of `JOIN FETCH` + pagination and `open-in-view=true`

Delivered in the agent (Hibernate 6 / jakarta): entities loaded, lazy loads with the statements they
trigger and whether they ran outside a transaction, rows read, attributes read through the entity getters,
an entity model from the annotations, HHH90003004 and open-in-view hooks; `/fq/findings` (N+1 with its
cause, useless EAGER, over-fetching, in-memory pagination, open-in-view) with evidence and the kind of fix;
the collector reads the agent's request counts for per-request comparisons. Trap scorecard: 7/7 detected,
witness clean. Inputs for phase 4: each finding's evidence (association, caller, attributes read,
statements), the plans and the column selectivity from phase 2.

## Phase 4 — LLM analyzer
Status: step 1 (evidence bundles), step 2 (the prover: identical JSON, finding gone, no new finding,
fewer statements and less SQL time, on a Testcontainers copy), step 3 (deterministic fixes for traps 2
and 4, generated from the bundles and proven: `fetch = LAZY`, Liquibase `CREATE INDEX CONCURRENTLY`
changeset checked on its plan), step 4 (LLM-generated fixes for traps 1, 3, 5, 6: Claude behind an
`LlmClient` interface, templates first, rejected fixes retried with the prover's reasons; all four proven on the
demo) and step 5 (trap scorecard "fixed and proven": 6/6 traps in scope, trap 7 left for later, witness clean,
asserted by `FixIT` from reference patches) done.
- Inputs: source code (entity, repository, service), plan, schema, endpoint profile
- Proposals: LAZY + `@EntityGraph` / `JOIN FETCH` per use case, DTO projections,
  `@BatchSize` / `default_batch_fetch_size`, `@Query` rewrites, indexes (Liquibase changeset,
  `CREATE INDEX CONCURRENTLY`)
- Configurable LLM: external API or local (Ollama)
- Mandatory automatic validation before any proposal:
  - strictly identical JSON snapshot of the response
  - fewer statements and less SQL time (integration test)
  - indexes validated on a real index (Testcontainers) with the plan before / after; HypoPG later, for
    production; SQL rewrites validated by a shadow run on a replica (result hashes)

## Phase 5 — Merge requests
Status: step 1 (selection of the proven fixes, one mergeable MR each: redundant fixes not opened, conflicting
ones deferred and proven again after the merge; descriptions from the proof; dry run) and step 2 (a regression
test per MR, written by the LLM, proven red on the current code and green with the fix by Maven) and step 3
(`publish`: branch + pull request on GitHub, idempotent, closed requests never reopened; GitLab later) done.
Step 4 (public sandbox repository for the demo's pull requests, `make sandbox-init` / `make sandbox-publish`)
prepared. Step 5 (trap scorecard "proposed as a merge request": traps 1, 2, 4 and 6 in 3 merge requests, each with
its regression test proven red then green; traps 3 and 5 deferred (same lines as trap 1's fix), trap 7 out of
scope, witness clean; asserted by `FixIT` from the frozen fixes and tests) done: release 0.5.0.
- Opened through the GitLab/GitHub API, one MR per fix
- Description: problem, proof (before/after), plan, added tests
- No automatic merge or deployment: human review is mandatory

## Phase 6 — Infrastructure right-sizing
Status: step 1 (ground truth and signals) done: infrastructure traps I1-I6 and the witness in `TRAPS.md`; the
agent's `/fq/jvm` (heap, live set, non-heap, GC, threads, `MaxRAMPercentage`, RSS, HikariCP pools and peaks
from their MBeans); the collector reads, without Prometheus, the pods (requests, limits, restarts, OOMKilled,
startup), the kubelets' cAdvisor (CPU usage, throttling, working set) through the API server proxy, the JVM of
every replica, and `pg_settings` / `pg_stat_database` / `pg_stat_activity`, summarized by
`/fq/collector/infra`. Step 2 (the deterministic `size` command: six rules, findings with their evidence and a
recommended configuration computed from the measurements, infrastructure trap scorecard) done: on kind, profile S,
I1-I4 and I6 detected (I6 with the `pool-overflow` overlay), I5 not triggered on profile S (the data fit), witness
clean. Step 3 (`prove-infra`, the infrastructure prover) done: each recommendation becomes a Kustomize patch,
replayed in the throwaway namespace `fq-prove` (workloads restarted cold, database first, same timed load), the
patches proven stacked (CPU first, requests last) against the latest accepted measurement, a control phase
measuring the replay's own noise, which the latencies are judged against; on kind, profile S: I1-I4 accepted (I3 in two steps, 500m -> 1 -> 2), I5
inconclusive (resolved by I4), I6 accepted on `pool-overflow` (pool 20 -> 10, sized for the pod a rolling update adds):
a rolling update under load gets stuck without the patch and completes with it. Step 4 (`mr-infra`: one merge request
per overlay holding the patches proven together, as a Kustomize component; written only if the overlay renders exactly
the manifests proven, deferred until the code fixes are part of the measurement; replay on the demo built with its code
fixes, `make image-fixed` + `FIXED=1`; sandbox with `deploy/`) done: `infra-dev` (5 patches) and `infra-pool-overflow`
(I6). Step 5 (trap scorecard "proposed as a merge request", `InfraMrScorecard`: 5/5 infrastructure traps in 2
merge requests, I5 not triggered on profile S, witness clean; a finding of one baseline run only is intermittent;
asserted from the frozen replays) done: release 0.6.0. Next: static fetch analysis (`lint`), then phase 7.
`lint` (static EAGER analysis: whole application, pull requests, per endpoint) done: release 0.7.0.
- API pods: requests/limits from the real p95, CPU throttling, JVM heap/GC,
  `MaxRAMPercentage` consistent with the memory limit; VPA in recommendation mode as a source
- Database: `work_mem` (from `temp_blks_written`), `shared_buffers`, `effective_cache_size`
- Cross-check: Hikari pool × replicas ≤ `max_connections`
- Always after the code fixes (never size for waste)
- Output: MR on Kustomize/Helm manifests (PostgreSQL on K8s, e.g. CloudNativePG) or Terraform (managed database)
- Progressive rollout (canary) + automatic rollback; never a live change

### "Memory safety net" option (temporary increase)
Keeps the service running while the fix is written, merged and deployed.
- Floor = base configuration: never an automatic decrease below it
- Mandatory ceiling (default ×2, configurable) + compliance with the namespace `ResourceQuota`
- Increase only on real signals: OOMKilled, GC pressure, sustained heap > 85 %
- Increase applied through a rolling restart (the JVM sets its heap at startup;
  `MaxRAMPercentage` × new limit)
- Leak detection: if consumption climbs again after an increase → stop, no further increase, alert
- Goes through Git: commit in an `fq-override` overlay (auto-merge allowed because it is bounded),
  otherwise ArgoCD/Flux reverts the change
- Override tied to the fix's MR: removed automatically once the MR is merged, deployed and consumption
  is back to normal → back to the base configuration
- Expiry: if the fix is not deployed after N days → alert (no abrupt rollback)
- Traceability: every increase = one commit with its justification (metrics + MR link)
- Possible implementation with a driven VPA (`minAllowed` = base, `maxAllowed` = ceiling);
  beware of conflicts with a CPU-based HPA
- Database: only parameters reloadable without a restart (e.g. `work_mem` per role);
  `shared_buffers` and anything requiring a primary restart stays in an MR with human review

## After phase 6 — Static fetch analysis (`lint`)
Finds EAGER associations in the source, before any deployment; the runtime profile then chooses the fix and
the prover decides. Planned as a command of `analyzer` (no new module); phase 7 keeps its number.
Status: first version done (`analyzer lint`, `make lint`): to-one associations left EAGER and calls to their
getter in the whole application; on the demo, trap 2 (`Book.publisher`) is reported never read, nothing else.
Pull request mode done: base and head linted, only the transitions reported (new EAGER never read, no longer
read: warnings), as GitHub annotations through the composite action `.github/actions/lint`. Per endpoint done
(`make lint ENDPOINT="GET /books"`): call graph from the controller method with JavaParser + its symbol solver,
joined with the agent's profile when given (`AGENT=`), which picks the candidate fix. On the demo the endpoints
found are those of the agent's `USELESS_EAGER` findings. The pull request warnings name the endpoints loading the association and those the change affects.
- Static, the main detection: to-one associations left EAGER (default or explicit) and where they are read
  (services, mappers), with three answers: never read, read, undetermined (entity serialized directly by
  Jackson, reflection mappers such as ModelMapper / `BeanUtils`)
  - first version: calls to the getter in the whole application; then per endpoint, with a call graph
  - usable on a pull request: warnings only, on the changed lines
- Runtime (the agent's `USELESS_EAGER` and profile, kept): how often the association is read and what it costs
  per endpoint, to prioritize, settle the undetermined cases and choose the candidate fix:

| Observed on the endpoint | Candidate fix |
|---|---|
| never read | `LAZY` alone |
| read on almost every request | `LAZY` + `JOIN FETCH` or `@EntityGraph` on that query |
| rarely read | `LAZY` alone, the occasional load is accepted |
| often read, few distinct targets | `LAZY` + `@BatchSize` or second-level cache, compared with `JOIN FETCH` |
| entity mostly loaded by id, association almost always read | none: keep EAGER (`find` already joins) |

- `LAZY` applies to the whole application: the other endpoints reading the association get their own fetch, and
  are replayed too (no new N+1, no `LazyInitializationException`)
- Prover: candidates replayed before / after and compared; the profile only measures the current code, so it
  suggests a fix but never proves it
- Later, other rules visible in the code: `open-in-view` left to its default, `JOIN FETCH` of a collection with
  a `Pageable`

## Phase 7 — Kubernetes operator
- `FlairQuery` CRD (target by labels, thresholds, base packages, associated database)
- Admission webhook injecting the agent (replaces the manual initContainer)
- Collector / analyzer as a Deployment and CronJob; results in the CRD `status`
- Fixes deployed through GitOps (ArgoCD/Flux) only

## Cross-cutting principles
- Read-only on production; no live SQL rewriting
- Only exception to automatic changes: the bounded, temporary memory increase,
  traced in Git, never an automatic decrease below the base configuration
- Fail-safe: the tool must never impact the observed application
- Every recommendation is proven (measurement or planner), never merely "suggested by the LLM"
- `demo-app/TRAPS.md` is the ground truth: detection and fix rates measured at every phase
