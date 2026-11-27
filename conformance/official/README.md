# Official MCP conformance manifests

Recorded run output was removed from the checkout on September 30. Historical
results below describe the original runs; artifact links refer to that earlier
commit. New run output belongs outside source control.

The current version-3 candidate-conformance gate also requires the
[selected legacy checks and HTTP runtime supplement](legacy/README.md): 41
official revision/profile combinations and 15 contracts per 2025 revision,
bound to the same candidate artifacts as the modern runner. The dated
preparatory observations below retain their original narrower scopes.

This directory owns Soklet's executable integration with the official MCP
server conformance suite. It is test infrastructure inside the core Soklet
repository, not a separate product or published `soklet-mcp` artifact.

The dedicated CI job checks out the official suite at the exact commit in
`upstream-pins.json`, verifies its complete source tree plus package, lockfile,
and vendored-schema hashes, installs the checked-in dependency refresh with
lifecycle scripts disabled, and builds its CLI explicitly. Before any upstream
code is executed, CI downloads the pinned Linux-x64 Node archive, verifies both the
checksum manifest and archive against reviewed SHA-256 values, extracts it,
and verifies the exact bundled npm version. After the explicit build, the
runner also requires the generated `dist/index.js` byte count and SHA-256 to
match the reviewed build identity before it executes that entry point. The job
has read-only repository permission and persists no checkout credential. It
never uses `npx`, a floating package, the suite's composite action, `--suite`,
`--force`, or `--expected-failures`.

“Complete source tree” means the reviewed digest of every regular file after
the documented exclusions; any missing, changed, or unmanifested file fails
before upstream execution. The suite install/build receives an allowlisted,
secret-free environment, an isolated npm cache, and empty npm user/global
configuration. `scripts/install-pinned-node-linux-x64.sh` records the verified
distribution as CI evidence.

CI installs the current dependency lock at `dependencies/package-lock.json`,
using `dependencies.mjs prepare` after verifying the original upstream source.
The refresh changes resolved dependencies without changing upstream
`package.json`, schema-validator versions, source, scenarios, or assertions.
After installation, build, and the advisory audit, `dependencies.mjs restore`
restores the original upstream lock and verifies the full source and built CLI.
The installed dependencies remain refreshed. This keeps the upstream source
pin independently verifiable while allowing dependency security updates.

The November 12 refresh removes all high and critical audit findings. The
remaining findings concern minimatch in the development-only ESLint chain and
esbuild's Windows development server; the Linux conformance job runs neither
lint nor a development server. Audit results remain visible and advisory.
The older September proposal is historical and is not the current install lock.

`upstream-pins.json` records the immutable suite and final-specification
identities, hashes, toolchain versions, and scenario-inventory digests.
`protocol-profile-evidence.json` is the separate production revision index: it
maps every immutable internal registry entry to the exact specification,
vendored schema, official-suite, scenario, checksum-bound golden, and Go/
TypeScript interoperability pins that define its evidence. The index
must contain exactly the sole `2026-07-28` production profile and the exact
`global-2026-deferred-r2c` method/parameter-ownership sentinel. The paired
`verify-profile-evidence.mjs` verifier rejects missing or extra revisions,
unknown or widened ownership, pin drift, untracked/non-regular/symlinked
evidence, and nondeterministic output; its self-test covers those fail-closed
paths. This index and its verifier are optional audit tools. The normal
conformance verification run does not require the index or its release-manifest
and Git-tracking checks. The runner verifies the pinned suite, schemas,
scenario inventory, golden messages, and actual protocol behavior directly.

The current gate is pinned to `@modelcontextprotocol/conformance`
`0.2.0-alpha.11`, commit `a983ba93c91e0bb31d0b6849eeb52f0ad1083107`.
`scenarios.json` preserves the 50 relevant names in exact CLI order: 40
`2026-07-28` core rows and ten Tasks extension rows. For Soklet 4.0.0, after the owner-approved
Roots/Sampling removal, its 46 `RUN` rows now include `completion-complete` and
exclude four scenarios whose assertions require Sampling or Roots:
basic-sampling, basic-list-roots, multiple-input-requests, and
capability-check. The last two names refer to generic concepts, but the pinned
upstream implementations specifically require those deprecated methods.
Elicitation-based local tests retain the generic behavior coverage. These
exclusions are explicit scope decisions, not successful conformance results.

The exact pinned Completion scenario was separately observed on 2026-09-19
against a dirty packaged development candidate: one `completion-complete`
`SUCCESS` and one `wire-schema-valid` `SUCCESS` over two JSON-RPC messages.
Independent validation of the captured request and response against the
checksum-pinned final `CompleteRequest` and `CompleteResultResponse` schema
definitions passed. The official scenario sends one prompt-argument request;
resource-template completion and conditional capability behavior rely on the
standalone public-fixture contract and named core JUnit supplements. This
observation freezes only Completion's expected
check profile. It is neither a full 46-scenario verification nor a clean
release-candidate receipt.

The subsequent 2026-09-19 full working-tree verification matched 45 of the
46 selected profiles, including Completion, and validated all 48 final-tag
golden messages. The unchanged `server-stateless` failures described below
keep the aggregate gate red. A matched profile containing an explicit
upstream skip is not exercised coverage. This run is development evidence,
not a clean release-candidate receipt.

The current elicitation-based development fixtures are production-tested and
bound by the error-mapping manifest SHA-256
`13cb8b1158958bc553d8d9b65cd454c2d3e1bcebdd054267e55d9dbb0336706c`
and result-envelope manifest SHA-256
`d30af23ceff1d32f03fc89c4aa77d69111cbc82ec0b9abf943dcf03ba0002e53`.
Historical dated checkpoints below retain their original hashes and results.

The historical native 2026-09-16 run passed 44 of the then-45 selected scenarios and validated
all 48 schema-bound golden messages. `server-stateless` remains **failing**:
`sep-2575-server-rejects-undeclared-capability` and
`sep-2575-missing-capability-http-400` both report `FAILURE` with
`details.untestable: true` because the pinned suite requires a diagnostic tool
whose assertions hard-code Sampling. Its other checks produced 26 `SUCCESS`
and the two existing mutable-list `SKIPPED` results. The fixture's elicitation
diagnostic is independently tested, but does not turn those raw upstream
failures into passing or skipped checks. The existing expected success profile
is unchanged. The owner accepted the narrow [P0-C check-level disposition](P0C_CHECK_DISPOSITION_2026-09-22.md) on 2026-09-22.
The runner now requires explicit `--p0c-policy accepted-2026-09-22` to apply
that decision in Phase 5 verification or release mode. It captures the raw
official failure and a paired real-socket Elicitation control, then verifies
the exact checks, fixture, suite, candidate JAR, and owner decision. The
aggregate status is `PASSED_WITH_REVIEWED_EXCEPTION`; the scenario row remains
`passed: false`, with the official exit code and two `FAILURE` results intact.
Every other scenario and the task-notification supplement must pass strictly.
This integration has passed a development run; immutable-candidate replay and
toolchain security disposition remain open. No expected-profile edit,
upstream source modification, or synthetic Sampling response is used.

The unfiltered `list --server` output
also includes 12 legacy-only rows; strict parsing validates those rows but
excludes them from this modern-profile inventory. Unknown extensions, missing
Tasks names, duplicate names, or reordered selected rows fail verification.

## September 29 bounded 2025 tool check

A separate preparatory runner now exercises five pinned official scenarios at
each of `2025-06-18` and `2025-11-25`: `server-initialize`, `ping`, `tools-list`,
`tools-call-simple-text`, and `tools-call-error`. Its fixture uses only public
Soklet APIs, declares one exact revision per JVM, registers two synchronous
tools, and binds to loopback. The runner starts a fresh JVM per scenario,
checks the exact raw check IDs/statuses and wire-message counts, and bounds
startup, execution, output, and shutdown. The CI step reuses the job's pinned
suite and packaged core JAR; it does not alter the 46-row modern selection,
profiles, final-tag validation, or release-candidate receipt.

The controlled 2026-09-29 development observation used a JAR freshly built
from clean commit `98092d27ce2b5bcc64d69b5416261002081e3155` (SHA-256
`64253678715421002d70ec2ea049650429a7af5ec31700cf03e6f5e1d784a727`).
The verified official suite was alpha.11 commit
`a983ba93c91e0bb31d0b6849eeb52f0ad1083107`, complete source-tree SHA-256
`e63d6f13100504101afdfd5cfd084c92d801e2b4466d68965aa2e0c48a87998d`,
and built CLI SHA-256
`b8355fba248c019b667a9c16289748ebfd85ca2668890812054b7997b8df8f3b`.
Its reviewed dependency-lock overlay had SHA-256
`4bbf44df937f30f99f56dcb359ec5ca67c8200241b279f49f25d4b646e38fa1f`;
the original upstream lock and source tree were restored and verified after
building. The `2025-11-25` scenarios produced 11 `SUCCESS`, one `INFO`
(optional session ID omitted), and no `FAILURE`, `WARNING`, or `SKIPPED` checks.
The `2025-06-18` scenarios produced 10 `SUCCESS`, the same one `INFO`, and no
`FAILURE`, `WARNING`, or `SKIPPED` checks. Every CLI invocation exited zero
with empty stderr; the separate fixture processes shut down cleanly.

This check covers only initialization, ping, listing, a simple text call, and
an application-level tool error. It does not claim complete 2025 conformance,
session state, GET SSE, other content kinds, prompts, resources, authorization,
OAuth recovery, or release-candidate qualification. Those remain separate
evidence obligations.

## September 29 expanded 2025 prompt/resource check

The legacy preparatory runner now includes nine additional applicable scenarios:
`prompts-list`, `prompts-get-simple`, `prompts-get-with-args`,
`prompts-get-embedded-resource`, `prompts-get-with-image`, `resources-list`,
`resources-read-text`, `resources-read-binary`, and `resources-templates-read`.
Together with the five existing scenarios, it runs 28 fixed revision/scenario
pairs sequentially. The fixture uses public APIs only, exposes four ordinary
prompts and three exact/template resource registrations, and omits completion,
subscriptions, and every other excluded legacy feature. The runner also
requires the exact prompt/resource catalog counts and bounds each JVM to
256 MiB and two processors.

The final local run used clean pushed commit
`3fe09465fd1241ffb785493fdff4a2074f8b0e0a`, JAR SHA-256
`c454eac7ff5fd58d564a2c1603133ed1c47a01210d2910be4d60f392ebe1184f`.
All 28 commands passed: June produced 28 SUCCESS/one optional-session INFO;
November produced 29 SUCCESS/one optional-session INFO. No check failed,
warned, or skipped. The suite validated 136 selected-revision wire messages,
and all fixture shutdowns were clean. The unchanged official source/CLI pins
were verified after the reviewed dependency overlay install/build.

See the [qualification review and raw receipts](../../release/mcp-legacy-qualification-2026-09-29/REVIEW.md)
for exact provenance and the separate Inspector/Claude observations. This
extends the development subset only; it does not alter the modern release
manifest, claim full legacy conformance, or qualify an immutable candidate.

Core scenarios retain the explicit `--spec-version 2026-07-28` selector. In
alpha.11 that selector excludes extension scenarios, so the ten exact pinned
Tasks names use the reviewed extension command template without a version
selector; the audited CLI default is `2026-07-28`. Neither path uses
`--force`, `--suite`, or expected-failure suppression.

The historical 2026-09-13 repin re-observed its 49 selected profiles against the exact built
CLI and the packaged working-tree JAR. The nine runnable Tasks scenarios
produced 44 successful checks. `tasks-status-notifications` still emits one
explicit upstream `SKIPPED` because its harness does not observe
`subscriptions/listen`; matching that profile is not a passing notification
delivery test. The same conformance runner also requires eight independent
candidate-JAR-only socket checks from `McpTaskNotificationSocketDriver`: exact
acknowledgment/filtering, authorization revocation, input-capability filtering,
duplicate-event terminal suppression, 256-ID coalescing, disconnect recovery,
reconnect/no replay, and real `tasks/cancel` acknowledgment plus terminal event.
Its 120-second command timeout has bounded supervised process-tree cleanup;
any missing/extra/reordered PASS record, stderr, timeout or nonzero exit fails.
Private retained-object proofs remain source-suite tests, not black-box claims.
This development evidence is not a release PASS receipt or a client-host smoke.
The [upstream dependency review](UPSTREAM_DEPENDENCY_REVIEW_2026-09-13.md)
records an unresolved external-toolchain risk disposition; publication is not
approved by this repin. DF-01 retains future same-revision growth obligations.

`earliestPhase` means the first phase in which a scenario is mandatory as part
of that phase's full gate. The 24 applicable non-MRTR scenarios other than
`server-stateless` and `tools-call-with-progress` are mandatory in Phase 4.
Those two scenarios, the ten remaining RUN MRTR scenarios, and the ten Tasks extension rows
are mandatory in Phase 5.
`dns-rebinding-protection` was additionally active as an early Phase 3 smoke
test because its production Host/Origin path already existed. The current Phase
4 selection runs all 24 owned scenarios through one common fullest-truthful
Phase 4 fixture; the historical 23-scenario Phase 4 gate is unchanged.
Each scenario receives a fresh deterministic JVM; the fixture never changes
its advertised capabilities to suit the selected scenario.

The fixture is a candidate-artifact-only black box. Development verification
compiles and runs against the packaged Soklet JAR declared by the project POM; release
verification instead uses the explicit checksum-locked main JAR. Its runtime
classpath contains only fixture classes plus the selected JAR, never
`target/classes` or `target/test-classes`. Normal configuration and handlers
use public APIs. The loopback-only fixture and independent Tasks socket driver
explicitly authorize their public test-data subscriptions with renewable
30-second grants; production's deny-by-default subscription policy is
unchanged. The September 19 replay caught the obsolete deny-all fixture setup
and reran both the simulator and official scenarios after that correction.
The public `McpToolRegistration.ArgumentTypeStage.inputSchema(...)` path
registers and enforces the exact official Profile 1 schema. The fixture imports
no `com.soklet.internal` type.
The same candidate-JAR-only build also compiles and runs the published
`com.soklet.conformance.transport` reference fixture. It exercises independent
HTTP/SSE engines, transparent decorators, termination-owning decorators, and
two-level owning stacks entirely outside the `com.soklet` package, including
stable graph identity, wrapped request dispatch, SSE broadcaster forwarding,
delegate-subtree proof, decorator-owned cleanup, and complete graceful results.
This is packaged development evidence, not release-candidate evidence; the
later release gate separately requires checksum-matched JAR/POM provenance and
the full current 46-profile run (including the explicitly declared upstream skips).

Every scenario row names the truthful fixture registrations or features it
needs and the local tests that supplement official-suite coverage. Existing
test names are used where the production seam already exists. Names owned by a
future phase are checked-in evidence obligations: they must be implemented and
green before that row can acquire an expected profile. Empty arrays are valid
for the four intentionally excluded retired-feature rows.

Expected profiles are evidence, not guesses. `expected-checks.json` binds all
46 currently selected rows to the exact alpha.11 commit. The prior 39 core profiles were
re-observed; `tools-list.phase4.v2` adds the upstream deterministic-order check.
Ten reviewed Tasks profiles were then frozen, with the notification skip reason
matched exactly. Every other new Tasks check succeeded. Completion's additional
profile records the separate 2026-09-19 local observation. The manifest remains
`currentImplementationPhase: 5`. Current hashes live in the machine-verified
pin/profile evidence files; historical checkpoint hashes below remain historical.
Null never means “accept anything”; it remains only on the four explicitly
excluded retired-feature rows.

The complete Maven soak profile passes four tests with zero failures, errors,
or skips on JDK 21 and JDK 26 in smoke mode and on JDK 21 in nightly mode. The
strict evidence verifier accepts exactly four scenario sections and three
Surefire suites with smoke profile SHA-256
`eaa1f52aad86dc2765200273a468801e938f5a6be1719845358c9aa57879bcd6`
and nightly profile SHA-256
`a20a70d6adb1fd2cb5909be76b219e38fc112524a12fc06552b26bdd8ec76d99`;
its self-test is green. This bounded soak evidence does not activate a profile,
advance the manifest phase, or constitute an official conformance verify pass.

The selected suite's schema is not substituted for the final specification
schema. The official checkout remains pristine, and Soklet separately
validates checked-in golden wire messages against the checksum-pinned final
`2026-07-28` schema to cover the known subscription-envelope drift.

`golden-wire/manifest.json` binds every JSON fixture to a concrete final-schema
definition and checksum. Production rows are byte-bound to the live listener
by `McpFinalTagGoldenWireProductionTests`, including the Phase 5
`input_required` tool exchange and the production-derived `inputResponses`
request/complete-response exchange. It also includes a protected request-state
exchange: the initial response emits listener-produced `requestState`, and a
fresh-ID retry echoes it with valid `inputResponses` before completing. The
Phase 5 progress exchange binds its initiating request, exact 0/50/100
notifications, and terminal response to one production SSE stream. A second
five-message production exchange binds a `subscriptions/listen` request,
acknowledgment, resource-list change, resource update, and graceful tagged
terminal result. Phase 3 unknown-method and Phase 5 missing-capability request/
error pairs brought the preceding corpus to 43 messages. The current corpus
adds a Phase 3 rate-limited tool request/error pair, a rate-limited
notification, and a Phase 4 strict-unknown-header request/error pair, bringing
the total to 48 production-derived messages; the earlier subscription terminal
schema canary has been replaced. The
validator uses Ajv and `ajv-formats` from the official suite's
verified lockfile, so no Soklet runtime dependency or second package
installation is added. These corpus additions are local production-listener/
final-schema evidence. The standalone progress observation is useful
diagnostic history. The later complete controlled observation is profile-
acquisition evidence, not the later activated Phase 5 verify gate. The fresh
verification and frozen profiles are recorded below.

The preceding 2026-08-20 protocol/capability reconciliation passed the focused
live golden suite 9/9 on local Corretto 17 and the pinned Corretto 21, the
broader protocol/capability gate 86/86 on Corretto 17, and the runner and
local-simulator self-tests. Full Corretto 17 clean verify passed 1,671/0/0/72 over
462 main and 196 test sources and built the main, sources, and Javadoc JARs.
The pinned official-suite checkout was not locally available, so at that
checkpoint final-tag Ajv validation of the expanded 43-message corpus remained
with candidate conformance. These are local snapshot checks, not immutable-
candidate evidence.

The previous policy/error reconciliation checkpoint was test- and golden-only.
Its exact slice passes 27/27 on the pinned local Corretto 17 and Corretto 21
toolchains, and the adjacent policy regression set passes 59/59 on each.
`McpFinalTagGoldenWireProductionTests` passes 11/11 on each JDK. An unsigned
Corretto 17 `clean verify` passes 1,677/0/0/72 over 462 main and 197 test
sources and builds the main, sources, and Javadoc JARs. No production behavior,
public API, or Phase 4/5/6 freeze inventory changed. At that checkpoint, the
canonical matrix was deliberately `FAILED`: 95 rows were `CORE_COMPLETE`, 116
were `RELEASE_GATED`, four were `APPLICATION_OWNED`, 18 were `NOT_APPLICABLE`,
and 29 remained `UNRESOLVED`. Final-tag Ajv validation of the current
48-message corpus had not been rerun locally and remained owned by candidate
conformance. These are local snapshot checks, not immutable-candidate evidence.

The preceding five-row compatibility reconciliation also proved that forged
client self-report cannot replace credential-selected identity and that valid
unknown extension settings remain opaque without inventing server support,
while malformed settings fail before admission. It adds an independent HTTP
response-head evidence surface without changing the official final-schema JSON
corpus. Its focused slice passed 33/33 on the pinned local Corretto 17 and
Corretto 21 toolchains. The separate authorization/CORS HTTP-head manifest at
`../golden-http-head/authorization-cors/manifest.sha256` binds three raw
production response-head fixtures: an exact Bearer challenge, an authorized
CORS preflight, and an empty CORS rejection.
`McpAuthorizationIntegrationTests` contains two test methods: one reads and
verifies those goldens, while the other asserts request and notification
challenge semantics. These fixtures cover an absolute `resource_metadata` URI
and operation scopes, modern and endpoint-registered request headers,
`Authorization`, `WWW-Authenticate` exposure, exact response-head order and
multiplicity, and fail-closed legacy session/replay-header rejection. They are
not Ajv inputs and do not alter the 48 final-schema JSON messages or 11 focused
golden tests.

An unsigned Corretto 17 `clean verify` passed 1,685/0/0/72 over 462 main and
201 test sources and built the main, sources, and Javadoc JARs. The only
production change was an internal policy-response denylist backed by a negative
production-source inventory; public API, signatures, and the Phase 4/5/6
freeze inventories were unchanged. At that checkpoint, the canonical matrix
remained deliberately `FAILED`: 100 rows were `CORE_COMPLETE`, 116 were
`RELEASE_GATED`, four were `APPLICATION_OWNED`, 18 were `NOT_APPLICABLE`, and
24 were `UNRESOLVED`. Final-tag Ajv validation of the expanded 48-message corpus was
not rerun locally and remains owned by candidate conformance. These are local
snapshot checks, not immutable-candidate evidence.

The preceding four-row HTTP-contract reconciliation added a third, independent
evidence surface without changing the official corpus: 24 canonical complete
HTTP response fixtures bound by
`../golden-http-contract/precedence-no-store/manifest.sha256` at SHA-256
`4aabcd57070ffd17f7eef5a825c1c2592d6cd96d2bfa907d0edd8d4d3193feea`.
Round 12 updates this local corpus with the modern in-band handler-error response.
This checksum refresh is source-index maintenance; it does not claim a fresh
external-client, official-conformance, or immutable-candidate qualification run.

Five contract tests—three real-listener goldens, one exhaustive response-
authority inventory, and one six-document manifest-digest parity gate—and four
initialize-diagnostic tests pass 9/9 in the current focused execution. Full
clean test previously passed 1,693/0/0/72 and 1,708/0/0/4,
respectively, over 462 main and 203 test sources. A subsequent local Corretto
17 package validation built all three JARs after allowing configured external
Javadoc links. These are local snapshot results, not immutable-candidate
evidence or pinned-Corretto-21 results.

The official final-schema corpus remains exactly 48 JSON messages with 11
focused tests, and the authorization/CORS corpus remains three heads with two
integration tests. The narrow internal diagnostic change implements no
initialization or session and leaves public API and freeze inventories
unchanged. At that checkpoint, the matrix remained `FAILED`: 104 rows were
`CORE_COMPLETE`, 116 were `RELEASE_GATED`, four were `APPLICATION_OWNED`, 18
were `NOT_APPLICABLE`, and 20 remained `UNRESOLVED`. Final-tag Ajv validation remains
owned by candidate conformance.

The subsequent 2026-08-21 core-result/error closure does not alter either
official-suite corpus. A separate checksum-bound core result-envelope corpus
contains 25 JSON/SSE fixtures and four production tests; its manifest SHA-256
is `00e38b4c5345b6c786d278919d7df2ade8d7d10ad9625455812bf172b203dce6`.
A second separate corpus contains twelve canonical complete HTTP fixtures across
the eight frozen ordinary error families and two production-listener tests;
its manifest SHA-256 is
`24060f946d47cf47e549f2c59030a3ee12fed601c9fad229a5d69ac21c67be45`.
Readable-`initialize` and path-specific errors remain separate supplemental
evidence. Five deterministic tests additionally freeze progress/error enqueue
and mapped-error/cancellation ownership in both winning directions.

The combined focused suite passes 21/21 and the adjacent group passes 195/195
on pinned Corretto 17.0.20.1 and local Corretto 21.0.11. Full clean test passes
1,704/0/0/72 and 1,719/0/0/4 over 462 main and 205 test sources; Corretto 17
package validation builds all three JARs. API diff/parser/freezes remain green
with 565 reviewed incompatibilities and unchanged 1,048/179/422 signatures.
No production behavior, public API, freeze, or version changes; the sole
production-source diff is a package-private no-op test hook at the existing-
stream enqueue boundary. At that checkpoint, the matrix remained `FAILED`:
106 rows were `CORE_COMPLETE`, 116 were `RELEASE_GATED`, four were
`APPLICATION_OWNED`, 18 were `NOT_APPLICABLE`, and 18 remained `UNRESOLVED`.
These are local snapshot results, not immutable-candidate evidence or release-
pinned Corretto 21 results.

The subsequent application-semantic closure does not alter either official-
suite corpus. The public-API-only
[durable-handle and secured-prompt patterns](../../src/test/java/examples/mcp/McpDurableHandlePromptApplicationPatternsTests.java)
and [resource, URI, filesystem, and cursor patterns](../../src/test/java/examples/mcp/McpResourceCursorApplicationPatternsTests.java)
contain eight executable tests for responsibilities that remain outside the
official schema layer and Soklet core. They move `MCP-BASE-015`,
`MCP-PROMPT-006`, `MCP-RESOURCE-006/007`, and `MCP-PAGE-004/007` to
`APPLICATION_OWNED`; distributed portable-cursor evidence remains unresolved.
No production behavior or public signature/freeze inventory changed; public
Javadocs now document the existing application-owned boundaries. Focused owner
evidence on Amazon Corretto 17.0.20.1+10-LTS is two separate 4/4 class runs
(eight tests total); the direct combined suite is 8/8 on local Amazon Corretto
21.0.11.10.1 (OpenJDK 21.0.11+10-LTS). The adjacent 12-class suite passes 66/66
on each JDK. Full `mvn -B -ntp clean test` passes 1,712 tests with zero
failures, zero errors, and 72 skips on Corretto 17, and 1,727 tests with zero
failures, zero errors, and four skips on local Corretto 21; both compile 462
main and 207 test sources. At that application-pattern checkpoint, the matrix
remained `FAILED`: 106 rows were `CORE_COMPLETE`, 116 were `RELEASE_GATED`, 10
were `APPLICATION_OWNED`, 18 were `NOT_APPLICABLE`, and 12 remained
`UNRESOLVED`.

The subsequent conditional-capability proxy closure is independent local
transport evidence for the already-green official missing-capability profile.
`McpConditionalCapabilityProxyRuntimeTests#proxyIdleExpiryCancelsSilentHoldAndSupportedControlForwardsSse`
drives a real two-leg loopback socket proxy with a manual monotonic idle clock.
The unsupported control observes zero backend and client-visible response
bytes through exact proxy expiry, one client-disconnect outcome, one
cooperative cancelation, no late result after retained-handler exit, and exact
framework cleanup. The capability-present control forwards the SSE head,
progress notification, and terminal result byte-for-byte through that same
proxy. The focused/adjacent gate passes 33/33 on local Amazon Corretto
17.0.20.1+10-LTS and local Amazon Corretto 21.0.11.10.1 (OpenJDK
21.0.11+10-LTS). Full `mvn -B -ntp clean test` passes 1,713/0/0/72 on
Corretto 17 and 1,728/0/0/4 on local Corretto 21, respectively, over 462 main
and 208 test sources. A narrow internal production observation-race fix preserves
an outer cancel transition's exact reason and cause; public API, signatures,
freeze inventories, and the version are unchanged. This proves one configured
loopback intermediary, not a universal proxy timeout or prompt
non-cooperative application-code exit, and it is not a new official-suite
result. At that checkpoint, `MCP-MRTR-011` became `CORE_COMPLETE`; the matrix
remained `FAILED` at 107 `CORE_COMPLETE`, 116 `RELEASE_GATED`, 10
`APPLICATION_OWNED`, 18 `NOT_APPLICABLE`, and 11 `UNRESOLVED`. These are local
snapshot results, not immutable-candidate evidence; the Corretto 21 run is not
release-pinned.

The subsequent queued-execution winner-election closure is independent local
runtime evidence and does not change an official-suite profile.
`McpQueuedExecutionWinnerElectionTests` uses a monotonic manual clock, staged
contenders, and a FIFO manual executor to enumerate all six total orders of
promotion, exact-boundary deadline, and client disconnect. Deadline before
promotion while still writable returns the exact queued 503/`-32603`; a
disconnect writes nothing; promotion first leaves the queued state and follows
the separately provisional active-deadline path. Its second cross-layer case
holds the observer-deferral gap after queued-deadline reservation, then makes
the outer request control unwritable before response handoff. It records zero
callback bytes, exactly one `CLIENT_DISCONNECTED` finish and one dequeue/gauge
removal. The one deadline-expiration occurrence and one abandoned response are
diagnostics for the reserved-but-unwritable attempt, not a second outcome. No
queued interceptor or handler runs and framework state returns to baseline.
The focused class passes 2/2 on pinned Amazon Corretto 17.0.20.1+10-LTS and
local Amazon Corretto 21.0.11.10.1; the adjacent Corretto 17 execution bundle
passes 53/53. Full `mvn -B -ntp clean test` passes 1,715/0/0/72 on Corretto 17
and 1,730/0/0/4 on local Corretto 21 over 462 main and 209 test sources. This
test-only slice changes no production behavior, public API, freeze inventory,
version, or official result. It closes `SOK-EXEC-005`; the current matrix
remains `FAILED` at 108 `CORE_COMPLETE`, 116 `RELEASE_GATED`, 10
`APPLICATION_OWNED`, 18 `NOT_APPLICABLE`, and 10 `UNRESOLVED`. These are
bounded local ordering results, not every possible scheduler/network
interleaving or immutable-candidate evidence; the Corretto 21 run is not
release-pinned.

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
inventory, manifest, version, or official result changes. `SOK-SIM-001` is now
`RELEASE_GATED` by the exact seven named gates. The current report remains
`FAILED` at 108 `CORE_COMPLETE`, 117 `RELEASE_GATED`, 10 `APPLICATION_OWNED`,
18 `NOT_APPLICABLE`, and 9 `UNRESOLVED`; the synthetic all-resolved report is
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
inventory, manifest, version, or official-result change. `MCP-PAGE-006` and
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
version, official result, or official 48-message/11-test corpus changes.
`MCP-BASE-011` is now `CORE_COMPLETE`; the current report remains `FAILED` at
109 `CORE_COMPLETE`, 117 `RELEASE_GATED`, 12 `APPLICATION_OWNED`, 18
`NOT_APPLICABLE`, and 6 `UNRESOLVED`, while the synthetic all-resolved report
is 115/117/12/18/0. The remaining IDs are `MCP-HTTP-020`, `SOK-VALID-002`,
`SOK-STATE-002`, `SOK-STATE-007`, `SOK-PRIV-001`, and `AMB-002`. This local
checkpoint adds no new official-suite claim.

The subsequent 2026-08-22 `MCP-HTTP-020` local-policy closure strengthens
`McpMirroredHeaderPublicRuntimeTests` at final source SHA-256
`2c3b912484bd96d0f2f73fc4c3b85fdf9760e22d895acf4145b962bd8fc0b303`.
Its existing real-listener path now proves that an unknown header named for an
unannotated body property cannot replace either converted or raw arguments:
`privilege=reader` remains body-authoritative while
`Mcp-Param-Privilege=administrator-canary` is absent from the successful
response. Existing exact fixtures bound the separate name-only diagnostic to
ten attempted events per server per monotonic 60-second window and 128 ASCII
bytes, attach neither values nor requests, and keep the independent default
aggregate to registered endpoint and bounded method dimensions under an
8,192-entry cap and the same downstream OpenTelemetry shape.

The focused class passes 6/0/0/0, the adjacent five-class set passes 29/0/0/0,
and full clean test passes 1,721/0/0/72 and 1,736/0/0/4 on pinned Corretto 17
and local Corretto 21 over 462 main and 211 test sources. No production
behavior, public API, freeze inventory, manifest, version, official result, or
official 48-message/11-test corpus changed. The pinned 40-scenario inventory
has no exact unknown-header diagnostic, redaction, quota, or cardinality
scenario; the adjacent standard- and registered-custom-header profiles are
not evidence for this Soklet policy. `MCP-HTTP-020` is now
`CORE_COMPLETE`; the report is 110/117/12/19/5 and the remaining IDs are
`SOK-VALID-002`, `SOK-STATE-002`, `SOK-STATE-007`, `SOK-PRIV-001`, and
`AMB-002`. Generic `Request`, `Throwable`, custom-collector, and
application-telemetry privacy remain under `SOK-PRIV-001`. This checkpoint
adds no official-suite claim.

The schema layer checks JSON message shapes only. HTTP status and headers,
CORS, SSE framing, cross-message order, ID correlation, filter containment,
and progress monotonicity remain production/local/official scenario duties.
The `byte` format is annotation-only, matching the official suite.

## Canonical Phase 5 run

First obtain the exact source commit recorded in `upstream-pins.json`. Before
installing or building it, run `verifyOfficialSuite(..., {requireBuilt:false})`
as the CI job does. Run `node conformance/official/dependencies.mjs prepare
/absolute/pinned-suite`, install there with `npm ci --ignore-scripts`, explicitly
run `npm run build`, and capture `npm audit --package-lock-only --json` while the
refreshed lock is in place. Then run `node conformance/official/dependencies.mjs
restore /absolute/pinned-suite` to verify the original source and built CLI.
With that exact built checkout,
compile and execute the local checkpoint as follows:

```sh
mvn -B -ntp -Dtest=McpFinalTagGoldenWireProductionTests clean package
mkdir -p target/conformance/official
sh conformance/official/build-public-fixture.sh \
  > target/conformance/official/public-fixture-classpath.txt
node conformance/official/local-simulator-self-test.mjs
node conformance/official/run-local-simulator.mjs \
  --classpath "$(cat target/conformance/official/public-fixture-classpath.txt)" \
  --project-root /absolute/project
node conformance/official/self-test.mjs --suite-dir /absolute/pinned-suite
node conformance/official/runner-self-test.mjs
mkdir -p target/conformance/official/phase-5
node conformance/official/run.mjs \
  --suite-dir /absolute/pinned-suite \
  --work-dir /absolute/project/target/conformance/official/phase-5 \
  --classpath "$(cat target/conformance/official/public-fixture-classpath.txt)" \
  --project-root /absolute/project \
  --java /absolute/jdk21/bin/java \
  --phase 5 \
  --mode verify \
  --p0c-policy accepted-2026-09-22
```

## Immutable release-candidate verification

`--mode release` executes the same current Phase 5 selection and exact frozen
profiles as `--mode verify`, but it fails before starting the fixture unless it
can bind the run to the selected `com.soklet:soklet` release POM, main JAR,
sources JAR, Javadoc JAR, candidate commit, protocol pin, and official-suite
pin. Release mode rejects Maven snapshot versions, matches the POM bytes with
the copy in the main JAR, and checks the classifiers for Soklet source and
Javadoc entries. It reads the four artifacts directly.

The preferred input is a separately reviewed, checksum-addressed manifest.
The manifest itself must be a regular non-symlink file, canonical two-space
JSON with one trailing LF, and its independently supplied SHA-256 must match.
Every artifact path is absolute and every hash is lowercase SHA-256:

```json
{
  "formatVersion": 1,
  "candidateCommit": "0123456789abcdef0123456789abcdef01234567",
  "protocolVersion": "2026-07-28",
  "suiteCommit": "a983ba93c91e0bb31d0b6849eeb52f0ad1083107",
  "coordinates": {
    "groupId": "com.soklet",
    "artifactId": "soklet",
    "version": "4.1.0"
  },
  "artifacts": {
    "pom": {
      "path": "/absolute/candidate/soklet-4.1.0.pom",
      "sha256": "<64-lowercase-hex>"
    },
    "mainJar": {
      "path": "/absolute/candidate/soklet-4.1.0.jar",
      "sha256": "<64-lowercase-hex>"
    },
    "sourcesJar": {
      "path": "/absolute/candidate/soklet-4.1.0-sources.jar",
      "sha256": "<64-lowercase-hex>"
    },
    "javadocJar": {
      "path": "/absolute/candidate/soklet-4.1.0-javadoc.jar",
      "sha256": "<64-lowercase-hex>"
    }
  }
}
```

Compile the unpublished fixture against that same main JAR, then pass the
workflow-trigger candidate commit and the reviewed manifest digest explicitly.
The project root must be a clean Git checkout whose exact `HEAD` equals that
commit; tracked or untracked changes fail the release run, and the supplied
candidate POM must be byte-identical to that checkout's `pom.xml`:

```sh
soklet_version=$(sh scripts/soklet-version.sh /absolute/project/pom.xml)
sh conformance/official/build-public-fixture.sh \
  "/absolute/candidate/soklet-${soklet_version}.jar" \
  /absolute/project/target/conformance/public-fixture \
  > /absolute/project/target/conformance/official/release-fixture-classpath.txt
node conformance/official/run.mjs \
  --suite-dir /absolute/pinned-suite \
  --work-dir /absolute/project/target/conformance/official/release-phase-5 \
  --classpath "$(cat /absolute/project/target/conformance/official/release-fixture-classpath.txt)" \
  --project-root /absolute/project \
  --java /absolute/jdk21/bin/java \
  --phase 5 \
  --mode release \
  --p0c-policy accepted-2026-09-22 \
  --candidate-commit 0123456789abcdef0123456789abcdef01234567 \
  --release-manifest /absolute/evidence/release-candidate.json \
  --release-manifest-sha256 '<reviewed-manifest-sha256>'
```

An orchestrator that already owns four independently reviewed artifact hashes
may omit the manifest and supply the corresponding `--candidate-pom`,
`--candidate-jar`, `--candidate-sources-jar`, and
`--candidate-javadoc-jar` paths together with each matching
`--candidate-*-sha256` option.
Mixing manifest and explicit-artifact inputs or omitting any member fails.

The runner rejects missing, empty, substituted, duplicate, or symlinked files,
hash mismatches, invalid JAR structures, snapshot versions, Maven coordinates
in the main JAR that differ from the POM, and
candidate, protocol, or suite-pin mismatches. Manifest/POM inputs are bounded
at 1 MiB and each JAR at 128 MiB. It revalidates the complete candidate before
every fixture launch and once after all scenarios. Only complete provenance
sets `releaseCandidateEvidence: true`; the evidence records the commit,
coordinates, pins, file names, sizes, and hashes. A later provenance mismatch
sets it back to false and fails the run. Release evidence uses class
`IMMUTABLE_RELEASE_CANDIDATE`; a successful gate still requires terminal
`status: PASSED`. This mode supplies the conformance runner half of the release
gate; the release orchestrator still owns the
isolated repository, build, signing, downstream, and publication evidence.

`build-public-fixture.sh` requires empty fixture and test-class directories,
compiles the fixture, transport references, and one same-package schema helper
with the candidate JAR as their only Soklet compile dependency, explicitly
disables annotation processing because the fixture uses programmatic
registration, and uses `jdeps` to reject any compiled dependency on
`com.soklet.internal`. It also compiles and runs standalone public-API contract
tests for both the exact Phase 5 registrations and the external transport graph
shapes. The test output also contains a public-API-only local simulator driver.
`run-local-simulator.mjs` derives the 36 core RUN rows from the pinned
`scenarios.json` manifest in exact CLI ordinal order, omitting the ten Tasks
extension rows (which have separate live and simulator coverage), executes every row
off-network against the packaged candidate, and byte-compares the driver's 36
PASS records. The driver covers real fixture handlers, response and SSE shapes,
Host/Origin/header policy, progress isolation, protected multi-round state, and
stopped/unbound diagnostics without opening a socket. Its classes are never
added to the emitted live-fixture runtime classpath.

The local simulator replay is a candidate-artifact development checkpoint. It
does not invoke the official CLI, replay the official expected-check multiset,
exercise kernel transport/backpressure/write-idle behavior, or establish
release-candidate provenance. Those remain responsibilities of the pinned live
verification and later release gates.
The deterministic capture/runtime boundary additionally proves that this
off-network path does not arm live write idle, retains its own exact bounded
capture-limit outcomes, and does not create transport failure when an
unrelated simulation completes. It intentionally does not reinterpret those
facts as kernel/TCP equivalence; live-listener tests remain the transport
authority.
`run.mjs` independently requires the exact fixture-classes/candidate-JAR pair
in that order: the fixed snapshot path in development mode or the validated
main-JAR path in release mode. It refuses missing, substituted, symlinked, or
exploded main/test class paths. The work directory must be empty.

The runner verifies the live 50-name modern-plus-Tasks inventory and both
reviewed digests before starting a server. It invokes each active row by exact
name and its reviewed core or extension command template,
then compares the complete
`(check ID, status, count)` multiset. Missing/extra outcomes, every
`FAILURE`/`WARNING`, unreviewed `INFO`/`SKIPPED`, a wire-schema harness error,
or a wire-success count mismatch fails independently of the CLI exit code.

Every npm-version probe, CLI, and Java child spawned by `run.mjs` belongs to its
cancellation supervisor. On POSIX the runner terminates the whole child process
group, escalating from TERM to KILL; Windows uses a documented direct-child
fallback. Retained output and waiter state are bounded, new spawns are rejected
after cancellation, and `runner-self-test.mjs` covers cooperative and stubborn
descendants, launch failure, signal handling, stale-waiter cleanup, pipe-drain
completion, timeout preservation, and output bounds. Official result trees are
also bounded by depth, file count, individual-file bytes, and aggregate bytes
before `checks.json` is read.

Generated check files, fixture/CLI logs, cleanup disposition, and
`evidence.json` belong under `target/conformance/official/`; none are checked
in. Verification evidence is written durably through `PREPARING`, `RUNNING`,
and terminal `PASSED`, `FAILED`, or `CANCELLED` states, so an early failure
still leaves an explanation. The CI job initializes a separate start marker
and uploads this tree even on failure.

For controlled profile acquisition, `--mode observe` may target only the
phase immediately after the manifest's current implementation phase. It
retains raw checks and reviewable profile drafts, uses evidence class
`PROFILE_OBSERVATION_ONLY`, and terminates as `OBSERVED`, never `PASSED`.
It is not a CI or release gate. Once profiles are reviewed and frozen, normal
verification uses `--mode verify` (the default) and requires the manifest's
exact current phase.

The reviewed 2026-08-08 Phase 5 acquisition exercised all 39 applicable rows
against the packaged public fixture. Its observation-only evidence contains
150 raw check occurrences: 147 `SUCCESS`, two exact `server-stateless`
`SKIPPED`, and one reviewed `server-sse-streams-functional` `INFO`, with zero
warning, failure, or harness-error outcomes. The skip reasons are exactly:

- `Server did not declare prompts.listChanged capability in server/discover`;
- `Server did not declare tools.listChanged capability in server/discover`.

Thirty-six automatic `wire-schema-valid` successes covered 103 messages. The
official suite does not route `server-stateless`, DNS rebinding, or the
multiple-streams scenario through that recorder, so those draft profiles carry
automatic counts `0/0`. The progress scenario retained its five-message
exchange; the 14 MRTR scenarios produced 23 ordinary successes plus 14 wire
successes over 48 messages. Every one of the prior 23 observed multisets and
wire counts matched its frozen Phase 3/4 profile exactly.

The first acquisition attempt found one fixture-only streaming-elicitation
schema defect. The corrected `test_streaming_elicitation` embeds a valid form
request whose `requestedSchema` contains `type: object` and an empty
`properties` object, using the matching registered elicitation declaration.
The rerun inspected one response frame and passed the no-independent-request
check. The durable external checkpoint
`../../../mcp/PHASE_5_PROFILE_OBSERVATION_2026-08-08.md` records acquisition
provenance, review digests, and the complete 16 draft multisets.

At the time, that observation did not change the active gate: the manifest
remained at Phase 4 and all 16 Phase 5 profile references remained null. The
later atomic activation retained the 23 historical IDs, added only the 16
reviewed profiles, advanced the phase/counts/default verification, and froze
the scoped Phase 5 API. The historical acquisition facts remain unchanged.

## Canonical Phase 5 development verification

The fresh `--phase 5 --mode verify` run against protocol `2026-07-28` and suite
commit `49103de6ed70804e940637bf3e9e29e4a3f54e64` passed all 39 selected
scenarios and all exact frozen profiles. Its evidence is classified
`CANDIDATE_ARTIFACT_DEVELOPMENT_ONLY`, records
`releaseCandidateEvidence: false`, and contains exactly 150 outcomes: 147
`SUCCESS`, the two reviewed `server-stateless` capability `SKIPPED` outcomes
listed above, and the one reviewed `server-sse-streams-functional` `INFO`.
Thirty-six wire-schema successes cover 103 messages; all 39 goldens then
checked in validated, and the focused golden-wire suite passed 7/7 at that
checkpoint. No warning, failure, or wire-schema-harness error occurred, every
standard-error stream was empty, and all 39 fixture processes exited cleanly.

The evidence SHA-256 is
`082d841697f472da97a822c4dba35e922378f170a7050eca400b32a3eeaf6fc1`;
the packaged candidate JAR SHA-256 is
`8da753893d18ba64c8442c1e235bab66ccf29d7fe7c177f99702cca252c1b1ad`.
A second clean final replay produced the same evidence digest and exact counts.
This is development-candidate evidence, not checksum-matched release-candidate
JAR/POM provenance. The durable external checkpoint is
`../../../mcp/PHASE_5_ACTIVATION_AND_VERIFICATION_2026-08-08.md`.

The historical Phase 4 gate ran all 23 Phase 4-owned scenarios. Every frozen
multiset and automatic wire-check count matched on a second fail-closed run;
all official
checks were successful except the one reviewed
`server-sse-streams-functional` informational outcome, which truthfully
records that the concurrent requests completed as independent JSON responses
rather than SSE streams. A fresh clean Corretto 21 candidate built from the
final frozen Phase 4 source passed the same exact gate on 2026-08-07, including
all 81 expected outcome occurrences and 22 independently validated golden
messages. This remains candidate-development evidence rather than
release-candidate evidence.

## Historical local development revalidation — August 15, 2026

The final 2026-08-15 local artifact-backed replay is green through both
independent paths: `run-local-simulator.mjs` passes 39/39 in exact manifest
order, and the pinned live official CLI passes the same 39 active profiles.
The fixture is built against the packaged snapshot artifact rather than a
source-tree Soklet classpath. These results are development evidence only;
they do not set `releaseCandidateEvidence: true` and do not replace the
required release-mode run against checksum-matched immutable JAR, POM,
sources, and Javadocs artifacts.

## Updating dependencies

Refresh resolved dependencies in an isolated checkout of the pinned upstream
commit with `npm audit fix --package-lock-only --ignore-scripts`, without
`--force`. Review the dependency changes and copy the resulting lock to
`dependencies/package-lock.json`. The helper verifies unchanged root package
declarations and schema-validator versions; npm verifies archive integrity.
Run the dependency helper self-test, install/build/audit/restore sequence, and
full local, official, and legacy conformance checks. Dependency-only updates
do not require changing protocol source, schema, scenario expectations, or
historical audit records.

## Updating a pin

A repin is a dedicated review. Update suite/spec identities, package and
schema hashes, exact inventory/order and digests, complete active profiles,
golden fixtures, and fixture behavior together. Import the reviewed final
schema and license with:

```sh
node conformance/official/scripts/import-final-tag-schema.mjs \
  /absolute/schema.json /absolute/LICENSE
```

The importer accepts only the currently reviewed bytes and refuses overwrite;
change its constants only as part of that dedicated repin.

If the repin changes `conformance/roadmap-readiness-deferred-features.json`,
regenerate `conformance/MCP_ROADMAP_READINESS_POLICY.md` with the exported
`renderRoadmapPolicy` function in `scripts/verify-mcp-roadmap-readiness.mjs`.
Review the generated diff, run the roadmap verifier and its self-test, then
run `scripts/verify-mcp-api-freezes.sh`; the generated policy is part of that
gate, not an independent historical document. Do not edit it by hand.
