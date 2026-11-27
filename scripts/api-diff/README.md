# Public API compatibility report

Run `sh scripts/api-diff/verify.sh` with Maven, Node.js, and JDK 21 to compare
the current public and protected API with the published 4.0.0 JAR. The
comparison produces the full and modified japicmp XML reports, a JSONL list of
incompatibilities, and a Markdown summary under `target/japicmp/`. Normal CI
posts the summary for review. Intentional API changes can appear directly in
this advisory report.

## Historical 3.5.1 comparison and freeze process

The description below records the old 4.0 development workflow. The optional
`scripts/verify-mcp-api-freezes.sh` selects that historical baseline explicitly.

The gate compares the checked-out Soklet source with the released 3.5.1
artifact and turns japicmp 0.26.2 XML into a reviewed, bidirectional set of
removed or incompatible JVM symbols.

Run it with a supported JDK, Maven, and Node.js available:

```sh
scripts/api-diff/verify.sh --historical-3.5.1
```

CI selects JDK 21 explicitly; the script itself uses the caller-selected JDK.
The Maven profile defaults to the 4.0.0 baseline and pins the japicmp version.
The historical command selects 3.5.1 and checks the older ledger. Running it
on 4.1 development sources will report changes made since that ledger was recorded.
It disables japicmp's text diff report because that renderer sorts generic
parameter templates in place before XML serialization. The XML and signature
snapshots retain source declaration order, so swapping `<T, R>` to `<R, T>`
fails the freeze gate.
The wrapper writes generated evidence under `target/japicmp/` and compares it with
`api/mcp/current-incompatibilities.jsonl` in both directions. It never updates
the reviewed file automatically.

The set includes every removed public or protected symbol even if japicmp
counterintuitively labels that removal binary- and source-compatible. Other
compatible `MODIFIED` containers are omitted; every change japicmp marks
binary- or source-incompatible remains included.

`scripts/api-diff/self-test.mjs` is dependency-free and exercises strict XML,
canonical incompatibility and selected-signature records, baseline-derived
ownership, and bidirectional comparison fixtures. It also verifies the reviewed
Phase 0 symbol counts and shared-host rationales. The immutable Phase 0 set
remains historical while the current incompatibility set and ownership
inventories evolve under review.

The aggregate Phase freeze gate is:

```sh
scripts/verify-mcp-api-freezes.sh
```

It first runs the compatibility gate above. It then derives the authoritative
current owner universe from the full japicmp report
`target/japicmp/mcp-api-freeze.xml`:

- every current, non-internal published `Mcp`-named type;
- every current shared host whose public/protected API references an MCP type;
  and
- every other current, non-internal public/protected API delta, which must be
  assigned to the reviewed non-MCP allowlist when it is unrelated to MCP.

Every owner must appear exactly once across the MCP phase/provisional
inventories or the non-MCP allowlist. The full report also supplies selected
signatures, so a type or member restored with the same signature it had in
3.5.1 remains visible even when the modified-only report omits it. The separate
modified-only report `target/japicmp/mcp-api-diff.xml` remains the source of the
canonical incompatibility set. Removed-only containers with no current-side API
do not become current owners, and `com.soklet.internal.*` is excluded.

For every phase listed in `api/mcp/frozen-phases`, the gate extracts canonical
current signatures and compares them bidirectionally with the reviewed
`api/mcp/phase-N.signatures.jsonl` snapshot. Generated signatures are written
under `target/mcp-api-freezes/`; reviewed snapshots are never updated
automatically. The aggregate also compares `api/mcp/provisional.includes`
bidirectionally with `api/mcp/provisional.signatures.jsonl`; “provisional”
describes the Tasks protocol/API maturity bucket, not an exemption from the
4.0.0 signature gate. `McpPublicApiInventoryTests` remains a fast, independent
source/class-tree guard, but it is not the authoritative baseline-derived owner
algorithm. CI invokes the aggregate gate on JDK 21, while local runs use the
caller's JDK.
