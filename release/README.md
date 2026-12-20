# Build checks and optional release reports

The owner's 2026-11-12 direction removes release-paperwork enforcement across
this project. Historical inventories, source hashes, seals, API freezes,
25-gate receipt sets, approval records, and candidate-history requirements do
not constrain development or publication preparation. Do not reseal or repin
these records to make a source change acceptable.

Run substantive build and behavior checks against the working tree:

```sh
scripts/validate-release-candidate.sh
```

This runs the full Maven verification with signing skipped and tests enabled.
Use Java 21 for publication artifacts and set `SOKLET_JAVADOC_HOME` to a Java 26
JDK for Javadoc. On Java 25 run `scripts/validate-release-candidate.sh --compatibility`.
The manual **Release Verification** workflow labels the Java 21 leg **Publishing
build** and uploads its POM, main, sources, and Javadoc JARs together. The Java 25
leg is **Compatibility check**. Validation prints SHA-256 values for the four
publication files; compare them with `promotion-preparation.json` when selecting
artifacts for signing.

The sibling job builds the javax, Jakarta, and OpenTelemetry adapters against
the selected core JAR. The [workflow](../.github/workflows/release-validation.yml)
defaults to the commit tagged `v2.1.0` in each adapter repository.
Use `javax_ref`, `jakarta_ref`, and `otel_ref` to select subsequent commits or
release tags. A second job builds the published `v2.0.0` adapter sources against
the same JAR. Set `toystore_ref` to the Toy Store revision under test and
`barebones_ref` to the Barebones revision containing the exact candidate JAR.
After committing the final core sources, refresh the bundled JAR from that
revision's JDK 21 publication build and compare its SHA-256 before committing
the Barebones update.

For example, dispatch **Release Verification** from the branch under test with
the full core commit SHA in `candidate_commit` and the corresponding full Toy
Store and Barebones commit SHAs in `toystore_ref` and `barebones_ref`.

The workflow resolves `candidate_commit` to one core commit at the start and
checks out that core SHA in the build and consumer jobs. If `candidate_commit`
is omitted, it uses the dispatch commit. Retrying a failed build or consumer
reuses the successful resolver's SHA. Rerunning all jobs resolves an explicitly
supplied branch again. Supply a commit SHA to keep that revision across full reruns.

Publication inputs use one artifact name per workflow run. Retrying a failed
consumer reuses the successful JDK 21 build; rerunning that build replaces the
artifact. Upload failure fails the producer so a failed-job retry can recover.
Diagnostic test-result artifacts remain separate for each attempt.

Pull requests and pushes to `feature/**`, `develop`, `master` and
`sse-audience-selection` run static analysis, protocol conformance,
documentation checks, packaged consumer builds, fuzz corpus replay and
a soak smoke test. Nightly runs exercise longer fuzz and soak tests.
The advisory API report compares the candidate with the published 4.1.0 JAR
and lists removed or incompatible public and protected symbols.
Run it locally with `sh scripts/api-diff/verify.sh`.

The standalone inventory and historical-evidence verifiers remain available for
optional historical investigation. The lifecycle, matrix-closure, and
version-transition verifiers are known to be out of date and fail on the current
tree; the matrix-closure self-test is stale too. They are not supported current
build checks. Do not change production code or refresh snapshots to make them green.

`release/release-validation-manifest.json` is retained because its `toolchains`
section is still read by the CI Java, Maven, and Go installers. Those executable
versions and download checksums are live build configuration. The manifest's old
gate, approval, and promotion-source fingerprints remain historical.

Publication preparation validates the selected artifacts, Maven coordinates,
signatures, and bundle bytes without requiring validation receipts or a reviewed
manifest. See [artifact preparation and publication verification](PROMOTION.md).
The user controls commits, uploads, publication, tags, and deployments; a formal
G4/G5 authorization record is not required.

The main website and generated Javadoc sites can be maintained independently.
Build and check their content as appropriate; no release ledger dictates their
source hashes, deployment order, or timing.

## Consumer and interoperability checks

The manual **Release Verification** workflow also runs the sibling projects and
the real TypeScript/Go SDK checks against the exact JAR from its JDK 21 publishing
build. Sibling sources use the workflow refs listed above. These are
ordinary compilation, behavior, and protocol checks; no receipt assembly or
source snapshot approval is involved.

To test current local sibling edits instead, keep their checkouts beside `soklet`
and run from `soklet/`:

```sh
export SOKLET_JDK21_HOME=/absolute/path/to/jdk-21
export SOKLET_JDK25_HOME=/absolute/path/to/jdk-25
node scripts/verify-sibling-projects.mjs "target/soklet-$(sh scripts/soklet-version.sh).jar" --workspace ..
```

The runner snapshots those source trees into temporary directories, installs the
selected JAR under a hash-specific local version in an isolated Maven repository,
and verifies the JAR actually used by the tests. It runs the javax/Jakarta
adapters and OpenTelemetry on Java 21 and ToyStore on Java 25. It compiles the
Barebones app, verifies its bundled JAR against the selected candidate, and runs
its documented main class with port `0`. It requests both example routes, sends
`SIGTERM`, and waits for the process to exit. The original checkouts and the
usual Maven repository are not modified. Use `--project NAME` to select
projects. An optional `--maven-cache /path/to/cache --offline` seeds the temporary
repository from an existing dependency cache; no cached Soklet release can replace
the selected JAR.

Release Verification can reuse JUnit and Maven plugins from a previous release
build or the regular CI test job. The sibling jobs copy those dependencies into
their own temporary repositories. Missing dependencies still come from Maven
Central. The sibling jobs never save their temporary repositories to the cache.

With Java 21, Node/npm, and Go 1.25 or newer on `PATH`, run both SDK roundtrips:

```sh
node scripts/verify-mcp-interoperability.mjs "target/soklet-$(sh scripts/soklet-version.sh).jar"
```

Append `typescript` or `go` to select one. The checked-in package lock and Go sums
verify SDK dependencies; no SDK Git checkout is required. The clients initialize,
list tools, verify a successful call and a returned JSON-RPC error, and close the selected-JAR fixture.
See [SDK check details](../verification/interoperability/README.md).

Normal CI also enforces Soklet's zero-runtime-dependency convention. Gitleaks
history scanning and the conformance tool's `npm audit` produce advisory reports
for investigation, without formal exception or expiry records. To run a local
redacted secrets report with Gitleaks installed:

```sh
gitleaks git --log-opts=HEAD --redact --report-format json --report-path /tmp/soklet-gitleaks.json .
```

Keep reports redacted. The secrets report includes historical findings and test
fixtures; triage findings on their technical merits. A scanner result is not a
release approval record.

The official conformance job installs the current dependency refresh from
`conformance/official/dependencies/package-lock.json`. Its prepare/build/audit/
restore sequence preserves the upstream source and CLI integrity checks.
See [conformance dependency installation](../conformance/official/README.md).
The September dependency disposition retained below is historical; its old
lockfile and audit counts do not describe the current CI installation.

Longer tests remain available when relevant:

```sh
SOKLET_SOAK_PROFILE=release mvn -B -ntp -f soak/pom.xml test
```

Use [the benchmark guide](../BENCHMARKS.md) for JMH comparisons of changed hot
paths. These checks need no benchmark approval receipt or historical ledger.

## Main website policy

The owner's October 12 policy keeps `soklet.com` independent of the library
release. The owner may deploy it at any time. It has no candidate gate,
release-manifest pin, frozen source or output hash, required release tag,
deployment order, or G4/U9/G5 dependency. Website edits and deployments do not
invalidate a library candidate or its receipts. Earlier website-gate records
remain historical provenance, not current requirements.

The site's own documentation, build, and source-link checks remain useful.
Before deploying pages that reference the 4.1 migration guide or new API
members, check those destinations on the public core branch and Javadoc sites.

Use the packaged Javadoc JARs for Soklet 4.2.0 and the javax, Jakarta, and
OpenTelemetry adapters 2.1.0. Each Javadoc site checkout has an importer that
verifies the JAR's SHA-256 and extracts it into a new directory for inspection:

```sh
python3 scripts/import-javadoc.py --jar /path/to/soklet-4.2.0-javadoc.jar \
  --sha256 "$JAVADOC_SHA256" --output /path/to/new-preview
```

Run this from the corresponding Javadoc site checkout and use the checksum
from the selected build. Verify the generated site before publishing it.

## Historical release notes (superseded 2026-11-12)

The material below records the former process. Its mandatory language, freezes,
receipt requirements, and approval procedures are historical, not current policy.
The current instructions above, and the local `AGENTS.md` project instructions
where present, take precedence. No historical result establishes that the
current code passed a test.

Recorded run output was removed from the checkout on September 30. Historical
results below describe the original runs; artifact links refer to that earlier
commit. New run output belongs outside source control.

The release validator is an explicit-dispatch, fail-closed skeleton for the
Soklet 4.0.0 candidate. It is deliberately separate from ordinary CI: its input
is a full candidate commit SHA, the workflow checks out that exact commit, and
any repository change requires a new commit and a complete new run.

Release-facing material is kept separate from the internal evidence ledger:

- [MCP quickstart](../MCP_QUICKSTART.md)
- [3.5.1 to 4.0.0 migration](../MIGRATING_TO_4_0.md)
- [dated MCP client/host compatibility](MCP_CLIENT_COMPATIBILITY.md)
- [application-owned OAuth resource-server pattern](MCP_OAUTH_RESOURCE_SERVER.md)
- [third-party attribution and redistribution audit](THIRD_PARTY_AUDIT.md)
- [security-claims audit](SECURITY_CLAIMS_AUDIT.md)
- [September Gitleaks history-scan triage](GITLEAKS_TRIAGE_2026-09-16.md)
- [owner-approved scanner false-positive dispositions](SCAN_FALSE_POSITIVE_APPROVAL_2026-09-16.md)
- [September 18 amendment retargeting two exact `Exchange` selectors](SCAN_FALSE_POSITIVE_APPROVAL_AMENDMENT_2026-09-18.md)
- [G5 promotion runbook](G5_RELEASE_RUNBOOK.md)—checked in but never executed
  without explicit G5 approval
- [no-rebuild Central promotion mechanics](PROMOTION.md)
- [packaged Maven, Gradle, and javac consumer smoke](../verification/consumer-build/README.md)
- [owner commit and publication-preparation checklist](OWNER_COMMIT_CHECKLIST.md)
- [historical-source dispositions and reviewed semantic anchors](PLANNING_AUTHORITY_DRIFT_2026-09-13.md)

The format-v2 manifest defines 25 ordered release gates. All 25 are configured
as `READY`, including the five downstream gates at their published commits.
`candidate-conformance` is `READY` for the exact dependency repin under the
[September 27 toolchain disposition](../conformance/official/DEPENDENCY_REPIN_DISPOSITION_2026-09-27.md).
`READY` records an executable, pinned validation path. The workflow records
candidate results in typed PASS receipts tied to the candidate commit.

After the owner-approved Roots/Sampling removal, current development fixtures
use elicitation. Production tests verify error-mapping manifest SHA-256
`13cb8b1158958bc553d8d9b65cd454c2d3e1bcebdd054267e55d9dbb0336706c`
and result-envelope manifest SHA-256
`d30af23ceff1d32f03fc89c4aa77d69111cbc82ec0b9abf943dcf03ba0002e53`.
These local results are not release receipts; dated historical evidence below
retains its original hashes.

Before the publication decision, the owner must resolve the separate V10 and
matrix historical-source retention gaps and acknowledge the recorded D1p
contract discrepancy. The [provenance disposition record](PLANNING_AUTHORITY_DRIFT_2026-09-13.md#required-owner-disposition-record)
is required by the G5 runbook; neither a green gate nor a matching current
inventory digest supplies that owner decision. Preserve frozen provenance
hashes. Current finite/privacy semantic repins and their reviewed reasons are
recorded separately in that document.

The [September 22 streaming inventory checkpoint](https://github.com/soklet/soklet/blob/070e37ba40107ae68563cbb0a9f9cff7a9f5ce89/docs/streaming-api-milestone-6b.md)
records the next current-only finite/privacy review, lifecycle harness
reconciliation and source-version census. Its development checks do not change
the release-gate universe or statuses, downstream commit pins, or historical
approvals. The independent MCP API refreeze was still pending at that checkpoint;
the [September 29 refreeze](../api/mcp/README.md#2026-09-29-current-mcp-g2-refreeze)
supersedes that requirement. The current API snapshots must still pass the
immutable candidate's API-freeze gate.

The former release process used five evidence producers. The following two
were blocking imported release gates for 4.0.0.

- `release-scans` combines candidate-bound CodeQL, SpotBugs, Gitleaks, and
  runtime-dependency reports. CodeQL and Gitleaks findings require exact,
  candidate-tracked, project-owner exceptions lasting no more than 30 days;
  HIGH and CRITICAL findings cannot be excepted. The exception registry records
  each approved finding, its approval reference, and its expiry. The scan gate
  fails on any finding without a matching current approval.
  See the [exception registry](release-scan-exceptions.json) and the
  [November owner decision](SCAN_FALSE_POSITIVE_APPROVAL_RENEWAL_2026-11-10.md).
- `mcp-benchmarks` executes the registered 3.5.1-versus-4.0.0 JMH comparison,
  retains the raw draft for review, and finalizes only the exact reviewed
  bytes. A score ratio below 0.90 additionally requires a hashed 4.0.0
  changelog entry describing the regression and a separate project-owner
  approval bound to that same reviewed draft.

The current minimum runtime and compiler target is Java 21; supported runtime
checks cover Java 21 and 25. Historical results and frozen planning records
retain the Java versions under which they were originally approved or run.

Release-scan artifact packaging now uses checksum-pinned Corretto 21, matching
the canonical candidate build, while analysis explicitly uses checksum-pinned
Corretto 21. The producer requires `Build-Jdk-Spec: 21` and verifies the main-JAR
hash before and after analysis. This fixes reliance on ambient `JAVA_HOME`
during candidate packaging: controlled local 17/21 builds produced different
JAR bytes, including their `Build-Jdk-Spec` metadata. Local tests of this change
do not establish that the Linux producer ran or that any immutable candidate
passed its scan gate.

The active scanner pins were refreshed from primary upstream releases on
2026-09-16: CodeQL CLI/bundle 2.27.0, CodeQL Action 4.38.0 (immutable commit),
Java queries 1.11.10, and SpotBugs Maven plugin 4.10.4.1 / engine 4.10.4.
Gitleaks 8.30.1 and Jazzer 0.30.0 were already current. The fuzz module now
aligns all JUnit modules with the 6.1.3 BOM; it does not replace Jazzer or use a
compatibility shim. These are current build/provenance pins, not a new security
approval or candidate PASS. Historical approved registry hashes, scan reports,
receipts, exclusion bytes, severity thresholds, and exception policy remain
unchanged. New candidate scans must use the refreshed pins; prior scanner
results do not establish that the updated candidate passes.

The current candidate filter also contains four exact class/method/parameter/
bug-pattern exclusions for the reproduced SpotBugs 4.10.4 synthetic-constructor
annotation-indexing false positives. Their [bytecode proof and review boundary](../docs/spotbugs-jspecify-constructor-analysis.md)
remain separate from historical approval. The producer extracts this filter
from the exact candidate commit and checks its current registry digest; it no
longer substitutes a historical filter. The owner approved the original four
exact exclusions in the [scoped decision](SCAN_FALSE_POSITIVE_APPROVAL_2026-09-16.md);
the two `Exchange` selectors' current constructor signatures are separately
authorized by the [September 18 amendment](SCAN_FALSE_POSITIVE_APPROVAL_AMENDMENT_2026-09-18.md).
Neither decision establishes a candidate PASS or satisfies unrelated policy
reviews.

Three longer-running producers remain available as advisory post-release
monitoring and are deliberately outside the manifest, candidate validator,
evidence bundle, and promotion decision:

- `fuzz-nightly-history` and `soak-nightly-history` run candidate-bound
  scheduled producers, retain exact-candidate daily state, require seven
  consecutive UTC days, and publish dedicated bundle-only artifacts once the
  registered histories are complete;
- `operational-history` runs a real HTTP, MCP, and SSE load producer for the
  registered 22,200-second window on a self-hosted Linux x64 runner. It samples
  actual process resources and framework metrics, audits semantic delivery,
  cardinality, trace logs, and canary containment, and has no shortened
  production duration switch.

The release workflow has separate `produce`, `finalize-benchmark`, and
`validate` phases. The finalizer and validator download exact artifacts from
named prior workflow runs; successful consumer artifacts contain only the
canonical bundle, while raw producer diagnostics are retained separately.
Before downloading evidence, the benchmark finalizer and validator ask the
GitHub Actions API for the named run and artifact and require the exact
repository, successful completed run, candidate commit, producer workflow,
allowed trigger, run attempt, and unexpired candidate/run/attempt-bound
artifact name. A run ID and artifact name alone cannot substitute a locally
manufactured benchmark draft or bundle. The final candidate must satisfy the
scans and receive benchmark review; it does not wait for or consume the three
advisory history artifacts.

The candidate-side consumer path is fail closed. The producer commands
validate the exact registered role basenames, and the release validator accepts
each result only as a pre-acquired canonical bundle named by its dedicated
environment variable:

- `SOKLET_RELEASE_SCANS_BUNDLE`; and
- `SOKLET_RELEASE_MCP_BENCHMARKS_BUNDLE`.

For each gate, candidate validation retains the immutable bundle, runs the
canonical importer against the clean candidate root, retains the imported
receipt, and converts only the receipt's verified ordered role descriptors
into the ordinary format-v2 gate evidence. A missing, symlinked, substituted,
wrong-candidate, or byte-changed bundle fails before PASS evidence is recorded.
The bundle, candidate commit, candidate tree, main JAR, POM, registry,
producer-workflow bytes, and gate-specific tracked inputs must all agree before
the importer can emit a receipt.

The shared producer-side bundle command is:

```text
node scripts/create-release-harness-bundle.mjs --gate <id> \
  --candidate-root <absolute-path> --evidence-root <absolute-path> \
  --output <absolute-path>
```

It derives the candidate identity from the exact clean checkout and built main
JAR, verifies every registered evidence role semantically, and creates a new
canonical immutable bundle without overwriting an existing file. The command
proves the bundle's byte consistency and registered semantics; it is not a
signature or an independent authentication of who ran the producer. Release
validation therefore accepts a bundle only from the named candidate-bound
workflow artifact, or from the trusted release operator when a contract
explicitly requires operator review/finalization. Merely possessing the
candidate checkout and this builder is not evidence that a scanner, sustained
run, or benchmark actually executed.

The checked-in registry, residual evidence, verifier, and verifier self-test
make `matrix-closure` `READY`. The candidate-contained registry now produces a
canonical `PASSED` report at 113 `CORE_COMPLETE`, 119 `RELEASE_GATED`, 12
`APPLICATION_OWNED`, 19 `NOT_APPLICABLE`, and zero `UNRESOLVED`. This closes
the local matrix; only the exact candidate workflow may record the typed PASS
receipt. `RELEASE_GATED` means that a row has
candidate-contained implementation or evidence anchors and that its remaining
immutable-candidate, sustained-run, or pinned-downstream
proof is owned by the exact named release gate or gates. It must not be used to
hide a local implementation, test, documentation, golden, or fixture gap.

The registry contains 263 rows. `MCP-CAP-005` is the nineteenth
`NOT_APPLICABLE` disposition and records the one jointly declined SEP-2577
warning SHOULD across logging and developer-tooling channels; its N/A closure
reason remains empty. All five former MCP-C residual rows now have their own
candidate-contained evidence and no row remains unresolved.

The candidate-contained [MCP privacy boundary](MCP_PRIVACY_BOUNDARY.md)
separates core redaction and bounded built-in telemetry from application,
fixture, downstream, and operator ownership. `SOK-PRIV-001` is now
`RELEASE_GATED`, with exactly `release-soak` and `soklet-otel` retaining its
sustained and downstream proof. Operational history remains advisory
post-release monitoring.

Two candidate-contained MCP-C artifacts close the request-state rows:

- [MCP_REQUEST_STATE_SECURITY_PROFILE.md](MCP_REQUEST_STATE_SECURITY_PROFILE.md)
  binds the sole built-in profile, exact cryptographic components, envelope,
  associated data, canonical plaintext, and rejection behavior to executable
  vectors; and
- [MCP_REQUEST_STATE_KEY_ROTATION_RUNBOOK.md](MCP_REQUEST_STATE_KEY_ROTATION_RUNBOOK.md)
  binds fleet sequencing, node-local atomic publication, old/new reservation
  races, demotion, drain/removal, rollback, and emergency revocation to the
  exact rotation tests.

`SOK-STATE-002` and `SOK-STATE-007` are now `CORE_COMPLETE` with no release
gates. Their row-specific documents and executable evidence do not borrow a
release-gate result or claim third-party security audit.

Lifecycle-bound test and process-harness closure is tracked separately in
`release/lifecycle-bound-harness-inventory.json`. Its verifier binds the
accepted-D1 legacy shutdown-timeout baseline, a line-addressed current-source
discovery census, method-level lifecycle arithmetic and outer guards, the
standard 60-second JUnit deadlock guard, and the five short-bound harness
families settled by the lifecycle plan. The verifier fails on source-line or
policy drift, an unclassified candidate, an unresolved migration action, an
unbounded startup without controlled-completion proof, or a lifecycle path
that does not fit its recorded guard. Imported test-fixture constructors retain
their declaring source hashes and contribute their policies and execution to
the caller's closure. The October 2 legacy expansion review covers 1,449 scopes
across 222 JUnit files; repeated revision/restart owners and shared request/read
deadlines are included in their composed bounds. Its adversarial self-test runs
before the inventory verifier during release-candidate validation. Ordinary push and pull
request CI does not run this release-governance census.

## D1p historical preview scope

D1p public-cutover evidence belongs to the already sealed historical preview,
not the final exact-version release candidate. Its original contract and
configuration remain at `release/d1p-evidence-contract.md` and
`release/d1p-evidence-config.json`; the seal binds approved preview
`95594f6594eddc499f3dc789d7a19dadf8efccf9`. The historical generation and
workspace/full verification commands are pre-G3 operations and reject the
existing seal. Do not regenerate its root/leaves during current preparation.

The current release validator runs the D1p adversarial self-test, not the
historical preparation/tracked verification chain. Final `api-freeze` evidence
comes from freshly generated compiler-backed reports against exact `4.0.0`,
together with the reviewed version-transition census and current candidate
contracts. The [U8 transition procedure](u8-candidate-flow-rehearsal.md)
distinguishes these checks from the prior snapshot-preview workflow. The
historical verifier's use of the word `candidate` and its linear-history rule
do not create an additional final acceptance gate or a new K/L history policy.

The [September 13 provenance record](PLANNING_AUTHORITY_DRIFT_2026-09-13.md#sealed-d1p-preview-preserved-evidence-separate-documentation-drift)
documents the matching sealed manifests and the separate September 6 change
to the historical contract's cardinalities. Current HEAD therefore does not
pass that historical tracked verifier; the contract's old claim that the
release validator invokes preparation/tracked is not an instruction for the
present exact-version workflow. Preserve those historical bytes and disclose
the discrepancy instead of rebinding the seal or asserting a D1p rerun.

## Retained implementation checkpoints

The optional `conformance/official/protocol-profile-evidence.json` audit index
binds the sole immutable production revision to its specification, schema,
official-suite, scenario, golden, and interoperability evidence; its strict
verifier/self-test can run directly and through the optional API-freeze wrapper.
A missing or extra profile, ownership-sentinel change, pin drift, untracked or symlinked
evidence, or nondeterministic report fails that audit. Normal conformance
verification does not require the index or its release-manifest and
Git-tracking checks.
Test-only injected profiles are intentionally absent from discovery and
candidate evidence.

The preceding 2026-08-20 protocol/capability golden checkpoint passed 9/9 on
local Corretto 17 and the pinned Corretto 21, 86/86 across the broader
Corretto 17 protocol/capability gate, and both runner and local-simulator self-
tests. Full Corretto 17 clean verify passed 1,671/0/0/72 over 462 main and 196
test sources and built all three JARs. The manifest bound 43 production-
derived messages; expanded-corpus final-tag Ajv validation remained with
candidate conformance because the pinned official-suite checkout was not
locally available. This is local snapshot evidence, not a candidate PASS
receipt.

The exact checksum-pinned Corretto 21.0.12.9.1 toolchain now drives
`core-jdk-21`, `static-analysis`, and `spotbugs`. At the initial JDK 21 gate
checkpoint, a same-version macOS arm64 local validation passed the full core
`clean test` at 1,681/0/0/4, reported
static-analysis `BUILD SUCCESS` with the existing advisory inventory after the
`SelfAssignment` fix, and reported zero SpotBugs bugs and errors. Current
post-fix Corretto 21 validation passes core `clean test` at 1,682/0/0/4 over
the unchanged 462 main and 196 test sources, with static-analysis clean compile
successful, the focused terminal/subscription set at 32/32, clean smoke at 6/6
plus its strict verifier and verifier self-test, and the cross-feature smoke
method at 10/10 repeated stress runs. These are local snapshot results, not
candidate PASS receipts. Historical Java 17 revalidation, before the Java 21 minimum migration, on local Amazon
Corretto 17.0.20.1+10-LTS passes `mvn -B -ntp clean test` at 1,667/0/0/72
over the same 462 main and 196 test sources. The two corrected methods pass
2/2 once and 20/20 across ten combined repetitions. Both corrections are
test-only synchronization: live transport smoke waits for the complete idle
snapshot, and observation containment waits for actual typed failure-log
publication before exact inspection. The original exact counts and timeout
assertions remain; production behavior, public API, and frozen inventories
are unchanged. This historical clean-test result does not replace the candidate's
pinned JDK 21 `clean verify` gate. `release-scans` is now `READY`, but no scan
PASS receipt exists until the exact candidate reports contain no unapproved
findings.

A subsequent containment revalidation on the pinned Amazon Corretto
21.0.12.9.1 toolchain (`java 21.0.12.1`) passes the exact
`mvn -B -ntp clean test` at 1,682/0/0/4 over 462 main and 196 test sources.
The focused platform-plus-virtual-thread containment matrix passes 30/30, and
20/20 complete repetitions cover 600 dynamic cases; the affected JDK 17
platform-thread matrix also passes 15/15. This is test-only synchronization:
containment waits now include the exact expected cleanup count before returning.
Expected cleanup counts, timeout bounds, and assertions are unchanged;
production behavior, public API, and frozen inventories are unchanged. These
local snapshot checks are not immutable-candidate PASS receipts or release
evidence.

A later subscription observer-scope revalidation on the same pinned Amazon
Corretto 21.0.12.9.1 toolchain (`java 21.0.12.1`) passes the exact full
`mvn -B -ntp clean test` at 1,682/0/0/4 over the unchanged 462 main and 196
test sources. The affected method passes 1/1 focused and 20/20 repeated runs;
`McpSubscriptionPublicRuntimeTests` plus
`McpSubscriptionRuntimeBoundaryTests` pass 26/26. The test-only correction
sets the per-authorization-partition subscription cap to one and holds the recovery
subscription open while the original disconnect observer's exact-once count
is asserted, preventing that recovery request's legitimate finish from
entering the first request's observation phase. No production behavior,
public API, Phase 4/5/6 freeze inventory, timeout, or asserted count changed.
This is local snapshot evidence, not an immutable release-candidate PASS
receipt.

Historical Java 17 application-execution revalidation, before the Java 21 minimum migration, on local Amazon Corretto
17.0.20.1+10-LTS passes the exact `mvn -B -ntp clean test` at 1,667/0/0/72
over the unchanged 462 main and 196 test sources. The affected method passes
1/1 focused and 20/20 repeated runs, and the full
`McpApplicationExecutionTests` class passes 10/10. The same affected method
also passes 1/1 on the pinned Corretto 21.0.12.9.1 toolchain. The test-only
correction uses an exact post-observer stable fence requiring both
`retainedExchanges == 1` and `queuedCleanups == 1` before inspecting the
dequeued snapshot. Existing timeout bounds and expected counts are unchanged;
production behavior, public API, and the Phase 4/5/6 freeze inventories are
unchanged. This is local snapshot evidence, not immutable release-candidate
evidence.

The previous policy/error reconciliation checkpoint was test- and golden-only.
Its exact slice passes 27/27 on the pinned local Corretto 17 and Corretto 21
toolchains, and the adjacent policy regression set passes 59/59 on each.
`McpFinalTagGoldenWireProductionTests` passes 11/11 on each JDK, and the
manifest now binds 48 production-derived messages. An unsigned Corretto 17
`clean verify` passes 1,677/0/0/72 over 462 main and 197 test sources and
builds the main, sources, and Javadoc JARs. No production behavior, public API,
or Phase 4/5/6 freeze inventory changed. At that checkpoint, the canonical
matrix was deliberately `FAILED`: 95 rows were `CORE_COMPLETE`, 116 were
`RELEASE_GATED`, four were `APPLICATION_OWNED`, 18 were `NOT_APPLICABLE`, and
29 remained `UNRESOLVED`. Final-tag Ajv validation of the expanded 48-message
corpus had not been rerun locally and remained owned by candidate conformance.
These local checks are not candidate PASS receipts.

The preceding five-row compatibility reconciliation closed the core rows for
admitted identity versus client self-report, unknown client-extension
fallback, Bearer challenge transport, authorization/CORS response-head
behavior, and legacy session/replay-header containment. A real listener keeps
credential-selected identity authoritative despite forged client metadata.
Valid unknown extension settings remain opaque admission input without
inventing or advertising core support; malformed settings fail before
admission. A safe Bearer challenge can carry an absolute `resource_metadata`
URI and operation scopes, but the application owns their meaning and standards
compliance. The independent CORS goldens cover `Authorization`, modern and
registered MCP headers, `WWW-Authenticate` exposure, exact order and
multiplicity, and fail-closed legacy-header rejection.

The focused compatibility slice passed 33/33 on the pinned local Corretto 17
and Corretto 21 toolchains. The separate authorization/CORS HTTP-head manifest
at `conformance/golden-http-head/authorization-cors/manifest.sha256` binds
three raw production response-head fixtures.
`McpAuthorizationIntegrationTests` contains two test methods: one reads and
verifies those goldens, while the other asserts request and notification
challenge semantics. This separate corpus does not alter the final-schema
corpus, which remains 48 JSON messages with 11 focused
golden tests. An unsigned Corretto 17 `clean verify` passed 1,685/0/0/72 over
462 main and 201 test sources and built the main, sources, and Javadoc JARs.
The only production change was an internal policy-response denylist for legacy
MCP session/replay headers; a negative
production-source inventory confines those names to that denylist. Public API,
signatures, and the Phase 4/5/6 freeze inventories were unchanged. At that
checkpoint, the canonical matrix remained deliberately `FAILED`: 100 rows
were `CORE_COMPLETE`, 116 were `RELEASE_GATED`, four were
`APPLICATION_OWNED`, 18 were `NOT_APPLICABLE`, and 24 were `UNRESOLVED`.
Final-tag Ajv validation of the
expanded 48-message corpus was not rerun locally and remains owned by candidate
conformance. These local checks are not candidate PASS receipts.

The preceding four-row HTTP-contract reconciliation closed readable
`initialize` and validated-unsupported-selector rejection diagnostics,
unsupported classified-notification handling, universal MCP HTTP `no-store`,
and exact validation precedence. The
separate `conformance/golden-http-contract/precedence-no-store/manifest.sha256`
binds 24 canonical complete responses at SHA-256
`4aabcd57070ffd17f7eef5a825c1c2592d6cd96d2bfa907d0edd8d4d3193feea`.
Round 12 updates this local corpus with the modern in-band handler-error response.
This checksum refresh is source-index maintenance; it does not claim a fresh
external-client, official-conformance, or immutable-candidate qualification run.

Five contract tests comprise three real-listener goldens, one exhaustive
response-authority inventory, and one six-document manifest-digest parity gate;
four diagnostic tests cover the positive post-JSON and negative pre-JSON/
unreadable-method boundary. Those two classes pass 9/9 in the current focused
execution.

Full clean test passes 1,693/0/0/72 and 1,708/0/0/4, respectively, over 462
main and 203 test sources; the JDK 21 total includes 15 extra virtual-thread
containment cases. A subsequent local Corretto 17 package validation built all
three JARs after allowing configured external Javadoc links. This corpus is
separate from the official 48-message/11-test and auth/CORS three-head/two-test
corpora. Public API and freeze inventories are unchanged. At that checkpoint,
the matrix remained deliberately `FAILED`: 104 rows were `CORE_COMPLETE`, 116
were `RELEASE_GATED`, four were `APPLICATION_OWNED`, 18 were `NOT_APPLICABLE`,
and 20 remained `UNRESOLVED`. These local snapshot checks are neither candidate PASS
receipts nor results from the release-pinned Corretto 21.0.12.9.1 toolchain.

The subsequent 2026-08-21 core-result/error closure binds two more independent
corpora without changing the official 48-message/11-test or authorization/
CORS three-head/two-test corpora. The 25-fixture core result-envelope manifest
at `conformance/golden-result-envelope/live/manifest.sha256` has SHA-256
`00e38b4c5345b6c786d278919d7df2ade8d7d10ad9625455812bf172b203dce6`.
Four production-listener tests and the checksum/source-authority inventory
exhaust Soklet 4.0's core `complete` and `input_required` envelope authorities;
extension result types remain separately bounded by `MCP-BASE-006`. The twelve-
fixture canonical complete-HTTP error manifest at
`conformance/golden-error-mapping/live/manifest.sha256` has SHA-256
`24060f946d47cf47e549f2c59030a3ee12fed601c9fad229a5d69ac21c67be45`.
Two production-listener tests cover all eight frozen ordinary mapping families
and both `-32021` paths; readable-`initialize` and path-specific error evidence
remain explicit supplements. Five deterministic tests freeze the two progress/
error enqueue orders and three mapped-error/cancellation ownership boundaries.

The combined focused suite passes 21/21 and the adjacent group passes 195/195
on pinned Corretto 17.0.20.1 and local Corretto 21.0.11. Full clean test passes
1,704/0/0/72 and 1,719/0/0/4 over 462 main and 205 test sources. Corretto 17
package validation builds the main, sources, and Javadoc JARs; API diff/parser/
freezes remain green at 565 reviewed incompatibilities and unchanged
1,048/179/422 signature counts. No production behavior, public API, freeze, or
version changes; the sole production-source diff is a package-private no-op
test hook at the existing-stream enqueue boundary. At that checkpoint, the
matrix remained deliberately `FAILED`: 106 rows were `CORE_COMPLETE`, 116 were
`RELEASE_GATED`, four were `APPLICATION_OWNED`, 18 were `NOT_APPLICABLE`, and
18 remained `UNRESOLVED`. These local snapshot checks are neither candidate
PASS receipts nor results from the release-pinned Corretto 21.0.12.9.1
toolchain.

The subsequent application-semantic closure adds the public-API-only
[durable-handle and secured-prompt patterns](../src/test/java/examples/mcp/McpDurableHandlePromptApplicationPatternsTests.java)
and [resource, URI, filesystem, and cursor patterns](../src/test/java/examples/mcp/McpResourceCursorApplicationPatternsTests.java).
They move `MCP-BASE-015`, `MCP-PROMPT-006`, `MCP-RESOURCE-006/007`, and
`MCP-PAGE-004/007` to `APPLICATION_OWNED`; the examples demonstrate the
application's durable repository, semantic authorization, canonical
filesystem containment, delivery-intent URI policy, and cursor snapshot/
integrity/expiry duties without attributing those facilities to Soklet.
Distributed portable-cursor evidence remains unresolved. No production
behavior or public signature/freeze inventory changed; public Javadocs now
document the existing application-owned boundaries. Focused owner evidence on
Amazon Corretto 17.0.20.1+10-LTS is two separate 4/4 class runs (eight tests
total); the direct combined suite is 8/8 on local Amazon Corretto 21.0.11.10.1
(OpenJDK 21.0.11+10-LTS). The adjacent 12-class suite passes 66/66 on each JDK.
Full `mvn -B -ntp clean test` passes 1,712 tests with zero failures, zero errors,
and 72 skips on Corretto 17, and 1,727 tests with zero failures, zero errors,
and four skips on local Corretto 21; both compile 462 main and 207 test sources.
At that application-pattern checkpoint, the matrix remained deliberately
`FAILED`: 106 rows were `CORE_COMPLETE`, 116 were `RELEASE_GATED`, 10 were
`APPLICATION_OWNED`, 18 were `NOT_APPLICABLE`, and 12 remained `UNRESOLVED`.

The subsequent conditional-capability proxy closure adds
`McpConditionalCapabilityProxyRuntimeTests#proxyIdleExpiryCancelsSilentHoldAndSupportedControlForwardsSse`.
Its real two-leg loopback socket proxy uses a manual monotonic idle clock. The
unsupported control observes zero backend and client-visible response bytes
through exact proxy expiry, one client-disconnect outcome, one cooperative
cancelation, no late result after retained-handler exit, and exact framework
cleanup. The capability-present control forwards the SSE head, progress
notification, and terminal result byte-for-byte through that same proxy. The
focused/adjacent gate passes 33/33 on local Amazon Corretto 17.0.20.1+10-LTS
and local Amazon Corretto 21.0.11.10.1 (OpenJDK 21.0.11+10-LTS). Full
`mvn -B -ntp clean test` passes 1,713/0/0/72 on Corretto 17 and 1,728/0/0/4 on
local Corretto 21, respectively, over 462 main and 208 test sources. A narrow
internal
production observation-race fix preserves an outer cancel transition's exact
reason and cause; public API, signatures, freeze inventories, and the version
are unchanged. This proves one configured loopback intermediary, not a
universal proxy timeout or prompt non-cooperative application-code exit.
At that checkpoint, `MCP-MRTR-011` became `CORE_COMPLETE`; the matrix remained
deliberately `FAILED` at 107 `CORE_COMPLETE`, 116 `RELEASE_GATED`, 10
`APPLICATION_OWNED`, 18 `NOT_APPLICABLE`, and 11 `UNRESOLVED`. These are local
snapshot results, not candidate PASS receipts; the Corretto 21 run is not
release-pinned.

The subsequent queued-execution winner-election closure adds
`McpQueuedExecutionWinnerElectionTests`. Its first method enumerates all six
total orders of promotion, exact-boundary deadline, and client disconnect with
a monotonic manual clock, staged contenders, and a FIFO manual executor.
Deadline before promotion while still queued and writable produces the exact
503/`-32603` response; disconnect writes nothing; promotion first leaves the
queued state and follows the separately provisional active-deadline path. The
second method holds the cross-layer observer-deferral gap after a queued
deadline is reserved, then makes the outer request control unwritable before
response handoff. It records zero callback bytes, one exact
`CLIENT_DISCONNECTED` finish, and one dequeue/gauge removal. One application
deadline-expiration occurrence and one abandoned response diagnose the
reserved-but-unwritable attempt without creating a second request outcome. No
queued interceptor or handler runs, cleanup remains once-only, and framework
state returns to baseline. The focused class passes 2/2 on pinned Amazon
Corretto 17.0.20.1+10-LTS and local Amazon Corretto 21.0.11.10.1; the adjacent
Corretto 17 execution bundle passes 53/53. Full `mvn -B -ntp clean test`
passes 1,715/0/0/72 on Corretto 17 and 1,730/0/0/4 on local Corretto 21 over
462 main and 209 test sources. This test-only slice changes no production
behavior, public API, signature/freeze inventory, or version. It closes
`SOK-EXEC-005`; the current matrix remains deliberately `FAILED` at 108
`CORE_COMPLETE`, 116 `RELEASE_GATED`, 10 `APPLICATION_OWNED`, 18
`NOT_APPLICABLE`, and 10 `UNRESOLVED`. These are bounded local ordering
results, not every possible scheduler/network interleaving, candidate PASS
receipts, or immutable-candidate evidence; the Corretto 21 run is not release-
pinned.

The subsequent off-network simulation boundary closure adds deterministic
internal and public evidence. Off-network capture never arms live write idle;
non-drained item/byte limits preserve retained frames, omit the offender, and
remain immutable once-only simulator outcomes. An unrelated simulation
completes while the limited handler still owns its slot, with balanced
accounting and no transport event. Separate real-listener tests remain the
authorities for bounded slow-reader TCP backpressure and actual response-
write-idle closure/interruption. The internal/public source SHA-256 values are
`7ab30148451fbef7e8a8131486cb67989ac133271797502920ef4aa2f1db6bd5` and
`b666ad1bcb6a3bca6e3af46505fe46b7365042b06189cc8daf41d5fb51e05350`.
The two selectors pass 2/0/0/0, both affected classes pass 25/0/0/0, and the
adjacent loopback/simulator bundle passes 26/0/0/0 on pinned Corretto 17 and
local Corretto 21. Full clean test passes 1,717/0/0/72 and 1,732/0/0/4 over
462 main and 209 test sources. No production behavior, public API, freeze
inventory, manifest, or version changes. `SOK-SIM-001` is now
`RELEASE_GATED` by `candidate-build`, `core-jdk-21`, `core-jdk-25`,
`release-soak`, and `candidate-conformance`; longer fuzz and soak histories
remain advisory. The current report remains `FAILED` at 108
`CORE_COMPLETE`, 117 `RELEASE_GATED`, 10 `APPLICATION_OWNED`, 18
`NOT_APPLICABLE`, and 9 `UNRESOLVED`; the synthetic all-resolved report is
117/117/10/18/0. This is deliberate simulator/live separation, not kernel,
TCP, or live write-idle equivalence.

The subsequent localized-cursor fleet application-pattern closure adds the
public-API-only `McpLocalizedCursorFleetApplicationPatternsTests` at final
source SHA-256
`10d872127f2a25632137899986ea75cfdfe838eb2d6fbfa395283285b678d567`.
It transfers only an exact opaque cursor across independently configured
simulator nodes, proves stable bounded retained-snapshot traversal and
locale/catalog/localization-revision binding, preserves identical bytes from
provider preselection through handler authentication, and maps every
exercised invalid classification to one fixed no-data application
`-32602`/400 error with zero lifecycle throwables. The exact selector passes
2/0/0/0, the adjacent six-class set passes 30/0/0/0, and full clean test
passes 1,719/0/0/72 and 1,734/0/0/4 on pinned Corretto 17 and local Corretto
21 over 462 main and 210 test sources. No production behavior, API, freeze
inventory, manifest, version, or gate-status change. `MCP-PAGE-006` and
`SOK-L10N-007` are now `APPLICATION_OWNED`; the report is
108/117/12/18/7 and the synthetic report is 115/117/12/18/0. This proves one
in-process two-node application pattern, not Soklet storage, key management,
replication, affinity, or a positive cache-TTL policy.

The subsequent `MCP-BASE-011` notification-identifier boundary closure adds
the public-API-only
`src/test/java/com/soklet/McpNotificationPublicRuntimeTests.java` at final
source SHA-256
`ce10724e565470bdcd6f005ad3d332ea473698f7c7754c765c3bfc73a8c3a3f5`.
Its two methods prove that classified inbound notifications always have an
empty HTTP transport body and bypass application request-handler and handler-
interceptor stages. Malformed JSON that fails before notification
classification is outside this claim. Outbound progress, subscription-
acknowledgment, and list-changed notification frames carry a method and omit
top-level `id`; nested `progressToken`,
`io.modelcontextprotocol/subscriptionId`, and cancellation `requestId`
parameter members remain legitimate. Only the method-free terminal result
retains the initiating request's top-level `id`. Soklet 4.0 registers no
extension-notification handler and exposes no arbitrary extension-notification
handler API. The exact selector passes 2/0/0/0, the adjacent set passes
83/0/0/0 on both JDKs, and full clean test passes 1,721/0/0/72 and
1,736/0/0/4 on pinned Corretto 17 and local Corretto 21 over 462 main and 211
test sources. No production behavior, API, freeze inventory, manifest,
version, gate-status, or official 48-message/11-test corpus changes.
`MCP-BASE-011` is now `CORE_COMPLETE`; the current report remains `FAILED` at
109 `CORE_COMPLETE`, 117 `RELEASE_GATED`, 12 `APPLICATION_OWNED`, 18
`NOT_APPLICABLE`, and 6 `UNRESOLVED`, while the synthetic all-resolved report
is 115/117/12/18/0. The remaining IDs are `MCP-HTTP-020`, `SOK-VALID-002`,
`SOK-STATE-002`, `SOK-STATE-007`, `SOK-PRIV-001`, and `AMB-002`. This local
checkpoint adds no new official-suite or release-gate claim.

The subsequent 2026-08-22 `MCP-HTTP-020` local-policy closure strengthens
`McpMirroredHeaderPublicRuntimeTests` at final source SHA-256
`2c3b912484bd96d0f2f73fc4c3b85fdf9760e22d895acf4145b962bd8fc0b303`.
Its real-listener path proves that an unknown header named for an unannotated
body property cannot replace converted or raw arguments. Existing exact
fixtures prove the separate name-only diagnostic is off by default and
bounded to ten attempted events per server per monotonic 60-second window and
128 ASCII bytes, without values or request attachment; the independent
default aggregate retains only registered endpoint and bounded method under
an 8,192-entry cap and the same downstream OpenTelemetry shape.

The focused class passes 6/0/0/0, the adjacent five-class set passes 29/0/0/0,
and full clean test passes 1,721/0/0/72 and 1,736/0/0/4 on pinned Corretto 17
and local Corretto 21 over 462 main and 211 test sources. No production
behavior, public API, freeze inventory, manifest, version, gate status,
official result, or official 48-message/11-test corpus changed. The pinned
40-scenario inventory has no exact scenario for this Soklet policy, so this
adds no official claim or release gate. `MCP-HTTP-020` is now
`CORE_COMPLETE`; the report is 110/117/12/19/5 and the remaining IDs are
`SOK-VALID-002`, `SOK-STATE-002`, `SOK-STATE-007`, `SOK-PRIV-001`, and
`AMB-002`. Generic `Request`, `Throwable`, custom-collector, and
application-telemetry privacy remain owned by `SOK-PRIV-001`.

The manifest pins published commits for Barebones, both servlet adapters,
ToyStore, and OpenTelemetry. Preflight checks verified the Barebones vendored
JAR and live HTTP responses, both default and override adapter builds, and the
candidate-only ToyStore and OpenTelemetry builds. The release workflow will
execute these gates against the committed candidate. The following results
describe earlier migration work:

- ToyStore's local 4.0 MCP migration passes 14/14 tests, including six MCP
  tests and exact per-request 401/403 coverage, but the migration is
  uncommitted and is not represented by the manifest's pre-migration pin;
- the current `soklet-otel` migration passes 36/36, but it remains uncommitted
  and is not represented by its pinned commit;
- at that historical checkpoint, the `soklet.com` migration passed its offline
  clean install, lint, and 33-route static-generation build while uncommitted.
  The former website pin requirement was superseded by the independent website
  policy above;
- both servlet integrations pass 158/158 at their 3.1.1 default and at the
  local 4.0.0 snapshot, but each required `soklet.version` POM edit is
  uncommitted and absent from the pinned 1.2.0 release commit; and
- Barebones compiles and passes its exact local live probes against the local
  snapshot on an ephemeral loopback port without disturbing the unrelated
  process on port 8080, but its two local source-tree changes, including the
  required noninteractive port override, are uncommitted and absent from the
  pinned public commit.

The 2026-09-13 owner decision supersedes the old servlet compatibility baseline:
adapters 2.0.0 require core 4.0.0. Their default and explicit-override tests must
both consume the same exact candidate JAR. The manifest targets adapter and
OTel 2.0.0 coordinates at the published migration commits.

The checksum-pinned TypeScript and Go interoperability harnesses are checked in,
pass against the local snapshot candidate, and are `READY`; the release run must
still execute them against the exact immutable candidate before either can
produce PASS evidence. The same distinction applies to every other `READY`
row, including the candidate build, JDK 25, API freeze, candidate Javadocs,
the JDK 21 core/static-analysis/SpotBugs gates, schema and deterministic fuzz
replay, smoke and release soak, the bounded two-listener localization fleet
fixture, conformance, and candidate
localization gates.

Change a gate to `READY` only in the same reviewed commit that supplies its
immutable pin and working validation entry point. A branch, tag, dirty sibling
checkout, or local substitution is never accepted as a pin.

The 4.0 candidate keeps static `tools/list` and `prompts/list` catalogs
immutable and caller-neutral after admission; their descriptors are not
authorization-filtered. A registered tool remains listed when it declares a
required client capability, while the matching call can receive `-32021`
after successful admission and before execution if that capability is absent. The list responses retain
private, zero-TTL protocol cache hints and HTTP `Cache-Control: no-store`;
this distinction is not an authorization boundary or an ETag/dynamic-catalog
promise.

## Contract

Once every gate is ready, the validator:

1. requires a clean checkout whose `HEAD` is the supplied 40-character SHA;
2. verifies the checked-in manifest and exact Corretto, Maven, Node, npm, and
   Go toolchains, rejecting any `READY` gate whose named toolchain is absent or
   unpinned;
3. performs one unsigned JDK 21 `clean verify` build and hashes the POM plus the
   main, sources, and Javadocs JARs; Javadoc alone uses the independently pinned
   Corretto 26 executable via `SOKLET_JAVADOC_HOME`, while compilation and
   Maven remain on JDK 21. It then runs the separately configured
   supported-JDK gates against the same candidate tree;
4. installs the already-built POM and main JAR with the pinned `install-file`
   goal into a fresh isolated Maven repository and byte-compares the result;
5. runs the API-freeze, candidate-Javadoc, JDK 21 clean-test, static-analysis,
   SpotBugs, schema-replay, deterministic-fuzz, smoke-soak, release-soak,
   bounded two-listener localization-fleet, and matrix-closure gates, retaining
   each gate's exact machine-readable and human-readable reports; matrix
   closure records a PASS only when its canonical report has zero unresolved
   rows;
6. imports scan and benchmark evidence only through their canonical gate
   contracts; the advisory fuzz, nightly-soak, and operational histories are
   neither requested nor recorded by candidate validation;
7. runs official conformance in release mode against the exact candidate bytes,
   requires `IMMUTABLE_RELEASE_CANDIDATE`, `releaseCandidateEvidence: true`, and
   terminal `PASSED_WITH_REVIEWED_EXCEPTION` evidence under the explicit accepted
   P0-C policy. The validator independently checks the two unchanged upstream
   failures, same-run real-socket controls, artifact identity, and strict success
   for every other scenario and the notification supplement. It also requires
   all 41 selected legacy combinations and 15 HTTP runtime contracts for each
   exact 2025 revision, with the same candidate artifact provenance and clean
   fixture teardown, then compiles and runs a library-neutral
   localization provider against the candidate JAR alone;
8. checks out every downstream at its exact manifest commit and invokes its
   candidate hook, including same-candidate default/override servlet matrices,
   candidate-only ToyStore and OpenTelemetry 4.0 migrations, Barebones
   startup/probe/termination, and the interoperability entry points; ToyStore
   alone runs under the separately pinned Corretto 25
   compiler/runtime because its POM requires release 25; and
9. rehashes the candidate and assembles a canonical evidence manifest only
   after the exact ordered 25-gate set has typed PASS evidence.

The version-3 candidate-conformance contract pins the Tasks-capable
`0.2.0-alpha.11-descriptive` suite and all 49 reviewed Phase 5 scenario
profiles (39 existing profiles plus 10 Tasks profiles). A profile match is
not a claim that every upstream check executed: `tasks-status-notifications`
contains one explicitly reviewed upstream SKIP. Its missing socket coverage
is supplied by eight independent Soklet candidate-artifact notification checks,
not counted as an upstream pass. Release evidence must include the exact
successful `taskNotificationSupplement` result; missing, false, reordered,
duplicate, or extra checks fail closed. The final-tag schema golden-message
count remains 48. The external toolchain's former security block was separately
resolved by the accepted
[September 27 dependency disposition](../conformance/official/DEPENDENCY_REPIN_DISPOSITION_2026-09-27.md).
The gate is now `READY` under that exact dependency overlay and fresh-audit
contract; this coverage is not a candidate PASS receipt or a waiver for changed
dependency findings.

Version 3 additionally requires the [selected legacy checks](../conformance/official/legacy/README.md)
and their HTTP runtime supplement under `legacy/evidence.json` in the same
conformance evidence directory. The modern selection and exception policy are
unchanged. Missing legacy profiles, altered check vectors, incomplete runtime
contracts, mismatched artifact/source/class identities, development receipts,
or unclean fixture teardown fail closed. The gate universe remains 25.

Each gate has one immutable evidence-contract ID and one manifest-selected
toolchain. `record-gate` requires the artifact descriptor plus an exact ordered
set of `role=path` inputs. Its receipt binds the gate ID, contract, canonical
command/profile/expectation, workflow run and job, candidate commit, and main
candidate-JAR SHA-256. Every role also fixes its media type, artifact type, and
basename. Duplicate, missing, extra, substituted, or misnamed artifacts fail
closed. Promotion independently revalidates that complete receipt structure;
it does not trust a generic list of nonempty paths.

The JDK 21 candidate build and every supported-JDK gate retain verified
Surefire reports; the JDK-specific gates also bind their checksum-verified
distribution receipts. The candidate-Javadoc gate runs the exact
`McpPublicJavadocTests` inventory contract and retains its Surefire reports,
Javadoc JAR, and standalone doclint output. The servlet `default-jar` roles and
Barebones `vendored-jar` role bind directly to the candidate descriptor's
`mainJar` bytes and SHA-256 during validation and promotion, not merely to a
role name or filename. Those three evidence contracts are version 2; prior
version-1 receipts cannot satisfy the changed contracts.

The `localization-fleet` gate is the real two-listener node-loss, revision-
drift, failed-reload, rolling-activation, reconnect, and cleanup fixture.
Production multi-host coordination remains an application/deployment
responsibility and is not represented as a fictitious Soklet-owned release
harness.

The soak module compiles source at the candidate commit, as documented in
`soak/README.md`; it does not claim to consume the candidate JAR. Artifact-based
gates use the checksum-matched JAR or the isolated Maven repository.

The candidate build uses the exact Corretto 21 compiler and Maven runtime.
The workflow independently installs the pinned Corretto 26 Javadoc generator,
exports only `SOKLET_JAVADOC_HOME` for it, and retains its checksum-bound
distribution receipt alongside the compiler receipt. The validator verifies
every full vendor build, runtime version, and compiler or Javadoc executable
version plus the default Maven runtime before any build. Corretto 21
is used for candidate packaging, `core-jdk-21`, `static-analysis`, and `spotbugs`.
Corretto 25 is selected only for `core-jdk-25`, `fuzz-replay`, `soak-smoke`,
and ToyStore; the other Java gates use Corretto 21 for execution, with
documentation generation consistently delegated to Corretto 26.
ToyStore and `soklet-otel` intentionally
have no default compatibility leg: both migrated sources target the new 4.0
API. The servlet integrations require core 4.0.0 and retain default-property
and explicit-override legs to test both build configurations, not older-core
compatibility. Every
Maven leg first proves that the downstream POM coordinates match the manifest,
that `soklet.version` is a concrete property, and that the direct Soklet
dependency uses it. The servlet POM defaults must be exactly
`com.soklet:soklet:4.0.0`; both legs resolve the descriptor-bound candidate in
the isolated repository. `defaultArtifactSha256` is null because there is no
independently pinned second core artifact, and no 3.x JAR is downloaded.
The validator checks the candidate as a regular, nonsymlink archive with its
expected checksum and Soklet core marker before and after each Maven leg,
and again during finalization. It then sets
`failIfNoTests` and independently verifies and retains nonempty Surefire XML
with at least one executed test, zero failures or errors, and exactly the
expected Soklet core on every test classpath. Every classpath JAR is inspected
by content regardless of its filename, and directories are rejected if they
contain a shadowing `com/soklet/Soklet.class`. Both Java archive identities and
checksums are retained as gate evidence, with the default and override core
identities/hashes required to agree. No `current`, `latest`, branch,
dynamic, or feature-only Java resolver is used.

The Barebones hook first requires the pinned repository's tracked
`soklet-4.0.0.jar` to match the candidate main JAR. It compiles and runs against
that vendored file without replacing it, rechecks its bytes and tracked
checkout afterward, and retains the original JAR as `vendored-jar` evidence.
A stale, missing, untracked, or symlinked vendored JAR fails before compilation.
It then exclusively reserves the sample's fixed IPv4 loopback port 8080 and
holds that reservation until immediately before process startup. If the port
is occupied, validation fails without probing or signaling its existing owner.
The hook requires the matching startup marker after Soklet has started,
probes only that exact address, terminates only the recorded child PID, and
proves that the same port can be rebound after shutdown. The sample needs no
environment-variable override or Docker-specific behavior.

The workflow has no publish or signing authority. Promotion remains a separate
maintainer-authorized operation and must consume the completed evidence
manifest without rebuilding. The release manifest pins the exact
`scripts/release-promotion.mjs` helper and
`scripts/promote-release-candidate.sh` wrapper paths and SHA-256 values;
configuration validation fails if either checked-in tool drifts from its
reviewed pin. The offline, upload, status-recovery, and published-verification
procedure is documented in `release/PROMOTION.md`.

## Checks

The dependency-free structural tests are safe to run without Maven or network
access. Direct lifecycle-inventory verification requires the accepted-D1 commit
recorded by the inventory to exist in the local Git object database:

```sh
node scripts/release-validation-evidence.mjs \
  validate-config release/release-validation-manifest.json
node scripts/verify-lifecycle-bound-harness-inventory-self-test.mjs
node scripts/verify-lifecycle-bound-harness-inventory.mjs
node scripts/release-validation-self-test.mjs
node scripts/verify-javadoc-toolchain-self-test.mjs
bash -n scripts/validate-release-candidate.sh
bash -n release/scripts/install-pinned-corretto-linux-x64.sh
```

The first command validates the currently recorded pins, exact gate order,
evidence contracts, toolchain references, and statuses. Adding
`--require-ready` checks that all gates are configured as `READY`.

After the final candidate commit exists, dispatch
`.github/workflows/release-validation.yml` from that commit and supply the same
full SHA as its input. A successful run
uploads the four unsigned candidate inputs and the complete typed gate-evidence
tree. Missing files, substituted artifact roles, extra, missing, or reordered
gate rows, failed/skipped suites, checksum drift, a changed `HEAD`, or a
workflow SHA mismatch prevents final evidence assembly.
