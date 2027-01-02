# Assertion packs: versioned assertion sets pulled in at runtime

A design note, not yet built. Written 2026-09-07 after the AMT assertions were
made to run by hand-staging a corpus and a store onto a shared volume - which
worked, and is not a mechanism anyone should have to repeat.

## What it would replace

Today an assertion set reaches the engine one of two ways:

* **baked into the image** - the international corpus, via jib
  (`/app/snomed-release-validation-assertions`) and the precompiled store as a
  classpath resource. Changing it means a rebuild and a redeploy.
* **staged onto a volume by hand** - what the AMT assertions currently do:
  654 scripts, a `groups.xml` declaring `amtv4` by category, and a 560-assertion
  `store.json`, with `rvf.assertion.resource.local.path` and `rvf.duck.store`
  pointed at them. Nothing reproduces it; if the volume were lost the pods would
  fail their hash check on restart.

Neither extends. A pack model gives one pattern for both, and for anything
else - a national extension, a project-specific rule set - without touching the
server.

## Why the engine can already almost do this

Nothing about the runtime assumes the image:

* the store is read from a **file path** (`rvf.duck.store`), and only falls back
  to the bundled classpath copy when that is unset;
* groups and policies are read from a **directory** (`rvf.assertion.resource.local.path`);
* `DuckAssertionService` holds the parsed store in a single lazily-populated
  `volatile` field, so a reload is a reference swap rather than a restart;
* `DuckStoreLocator` already verifies every assertion's recorded `sha256`
  against the corpus file of the same name and REFUSES a mismatched pair.

The AMT run proved the paths work: 200 assertions executed, 0 skipped, with no
image change and no chart change.

## What a pack has to contain, and why

The server cannot compile SQL. Transpilation is done by `publish_store.py` with
sqlglot in Python, at publish time, which is why the store exists at all. So a
pack is a **published artefact**, not a folder of scripts: it must carry the
compiled statements, and the sources beside them so the hash check still means
something.

    pack.json          name, version, formatVersion, generator, digest
    store-fragment     the pack's own assertions (uuid -> statements, sha256)
                       plus any macros and prerequisites it needs
    scripts/           the SQL those hashes are of
    groups.xml         the group rules it contributes

## The merge rules, taken from what the store actually holds

Comparing the 360-assertion base store against the 560-assertion AMT build:

| section | base | AMT | rule |
|---|---|---|---|
| `formatVersion`, `generator` | 1 | identical | **must match exactly** - a pack compiled by a different sqlglot is a different language |
| `sentinels`, `runIdSentinel`, `qaResultToken` | identical | identical | **must match exactly** - substitution contract |
| `knownTables`, `tableColumns` | 103 / 90 | identical | union; overlapping keys must be identical (DDL-derived) |
| `assertions` | 360 | 560 | additive; **uuid collision is an error** |
| `prerequisites` | 1 | 1 | union by file; same file must have the same hash |
| `ports` | 20 | **19** | union BY MACRO NAME; same name with a different body is an error |

That `ports` row is the wrinkle, and it is why this note exists rather than a
patch. Ports are DuckDB **macros emitted per publish**, not per corpus - the AMT
build has nineteen where the base has twenty, and carries its own
`get_cr_ADRS_PT` among them. So a pack cannot just append its ports; the merge
has to union by name and reject a redefinition, or one pack silently changes the
meaning of another pack's SQL.

## Configuration

    rvf.assertion.packs[0].url      https://github.com/aehrc/rvf/releases/download/amtv4-2026.09.1/amtv4-pack.tgz
    rvf.assertion.packs[0].digest   sha256:...
    rvf.assertion.packs[0].tokenRef a secret holding a PAT, for a private repo

Pinned versions and digests, never `latest`: a pack is executable SQL fetched
over the network, so this is remote code execution by design and the only
defence is that the operator named exactly what they trust. A private repo needs
a token, which is a secret reference rather than a value.

## Endpoints

    GET  /assertions/packs              installed packs, versions, digests, counts
    POST /assertions/packs/refresh      re-fetch the configured packs and swap
    POST /assertions/packs              upload a pack directly (air-gapped case)

Refresh must be atomic and must not disturb a running validation: stage, verify,
merge, then swap the reference. A run already holds its own snapshot, so an
in-flight validation keeps the assertions it started with.

## The part that must not be forgotten

**Provenance in the report.** A report currently records the corpus by
implication - the store was baked into the image, so the image tag identified
it. Once packs are pulled at runtime, "which 200 assertions produced this
report" becomes unanswerable unless the report says so. So a run must record
each pack's name, version and digest, the same way it records the release under
test. Without that the pack model trades a rebuild for a silent drift, which is
the same failure the store/corpus hash check exists to prevent.

**Whitelists key on assertion uuid.** The AMT ids are derived from the FILENAME,
so renaming a script retires one assertion and creates another. A pack's version
should therefore be allowed to change the assertions it contains, but an id must
mean the same check across versions - and a pack that renames files needs to say
so in its release notes, because whitelist entries will detach.

## What this generalises

The international corpus becomes a pack like any other, published by its own
pipeline rather than vendored into the image. So does any national extension.
The image then ships an engine and no assertions at all, which is the right
shape: the engine's version and the assertion set's version are different
questions and should not be answered by one tag.


## Implemented: the merge, 2026-09-08

`DuckStorePacks.merge(List<Pack>)` in
`src/main/java/org/ihtsdo/rvf/core/service/duck/`, with `DuckStorePacksTest`
pinning one rule per case - 13 of them, each a way for two packs to combine
into a store that runs and reports the wrong thing.

`DuckStore` gained the accessors the merge needs (`toJson`, `formatVersion`,
`runIdSentinel`, `qaResultToken`, `knownTables`, `transpilerVersion`), and the
merged store records every pack's name, version, digest and assertion count -
because once packs are fetched at runtime, that is the only thing that can
answer "which assertions produced this report".

**Proven against the two real stores.** Merging the committed 360-assertion
international store with the 560-assertion AMT build is REFUSED, with exactly
three conflicts:

    assertion 7e70ea3e... differs (component-centric-snapshot-complexmap-group.sql)
    assertion 6e70ea3e... differs (component-centric-snapshot-extendedmap-group.sql)
    assertion 6c37bee7... differs (release-type-snapshot-delta-...-refset.sql)

Those are precisely the three assertions the publisher fix changed today, so
the AMT build is a stale pack - and the merge says which assertions are stale
rather than producing a store that mixes two publisher versions. That is the
mechanism working on the first real pair it was given.

It did not object to 20 ports against 19: union by macro name, and the AMT
build defines nothing that contradicts the international prelude.

## Implemented: fetch, verify and swap, 2026-09-08

`AssertionPackFetcher` fetches each configured pack and checks its sha256
BEFORE parsing - not after, because parsing attacker-controlled JSON to find
out whether it is the right JSON has the order backwards. An unpinned pack is
refused when the source is built, so a deployment cannot start with one
configured and discover it on the first refresh. `file:` URLs are accepted
deliberately: it is how today's shared-volume layout feeds the engine and how
this is tested without a network.

`DuckAssertionService.reload` builds the whole corpus - merge, then
`DuckAssertionSource` - before publishing anything, and the swap itself is two
volatile writes. A validation already running holds its own reference and
finishes against the corpus it started with, which is what you want: a run that
changed assertion sets halfway would produce a report describing neither. The
bundled store is always the base, so a pack set cannot quietly replace the
international corpus.

Configuration is `rvf.assertion.packs`, one entry per pack:

    name=amtv4;version=2026.09.1;uri=https://...;sha256=<hex>;authHeader=<ref>

Semicolons because a URL contains commas far more often, and Spring splits list
properties on commas. The token is a header supplied by configuration and never
part of the URL, because a URL ends up in logs.

Endpoints: `GET /assertions/packs` reports name, version, digest and assertion
count per pack; `POST /assertions/packs/refresh` re-reads what is configured
and swaps. 409 with every conflict listed for a merge conflict - not a server
fault, two packs that cannot be combined - and 502 for a fetch or digest
failure. Both leave the corpus untouched.

`AssertionPackReloadTest` drives all of it against a real `HttpServer`, because
the failures that matter here are the ones a mock cannot show: a body that
arrives and is not what was pinned; a 404 from a repository that moved a
release asset; a pack that parses, verifies, and then redefines the base pack's
macro. In all three the previous corpus is still serving afterwards, which is
the invariant - the failure to design against is not an exception but an engine
serving a half-applied assertion set, because that reports a release as clean
for assertions it no longer holds.

## Proven with the real extension pack, 2026-09-08

An AMT-only pack was published from the 200 extension scripts and merged with
the bundled store:

    bundled store          360 assertions
    amtv4 pack             200 assertions, 217KB, sha256 eee2c389...
    merged                 560 assertions, 20 ports, no conflicts
    amtv4-keyworded        200 in the merged store
    provenance             both packs recorded, with the pack's digest

So the mechanism does what the hand-staged volume does today, with three
differences that are the entire point: the pack is a published artefact rather
than mutable state outside git, its digest is pinned so a run is reproducible,
and the report says which packs produced it.

## The base has an identity now, 2026-09-09

It reported as the literal `bundled`, with `bundled` for a version and for a
digest, so a report could say only that the assertions came from something
bundled — not which assertions — and nothing could be *required* of it:

    pack   international 2026.07.27 sha256:d6f0a930e8acd55f (corpus 0160dd2ee830)

Version is the corpus's own commit date, so a rebuild of unchanged inputs
produces the same identity, and dates are orderable where a sha is not — which
is what "requires at least" needs. The digest covers every assertion's source
hash and the prerequisites, and the engine **recomputes it on load**: a digest a
runtime repeats is a claim, one it recomputes is a fact. Editing either an
assertion's hash or the prerequisite's in the real 360-assertion store is
refused, naming both digests.

**The gap this closed was on the NORMAL deployment.** `loadedPacks()` is
configuration, so a deployment pinning no packs answered `[]` — the report and
`GET /assertions/packs` said nothing at all about the assertions that ran,
precisely where nothing else could. Both now read `DuckStore.provenance()`,
which is the merged pack list when there is one and the store's own identity
when there is not. One owner of the answer, and it is the artefact.

One ordering trap, since the endpoint hit it: `loadedProvenance()` reads what is
serving and never forces a load, so asking it before `findAll()` on a cold
server reports no provenance beside a count of 360.

## A pack can say what it needs, 2026-09-09

The failure this makes impossible happened for real: when the publisher
regression dropped `substring_index`, four assertions died at RUN time with
"Scalar Function with name substring_index does not exist". The pack had
fetched cleanly, matched its digest and merged without a single conflict —
every check passed and the corpus was broken. A pack that states what it needs
of its base fails at merge instead:

    "requires": [{"pack": "international", "atLeast": "2026.07.27"}]

`atLeast` for a floor, `digest` for an exact corpus, exactly one per entry.
Published with `--requires international:atLeast=2026.07.27`, repeatable.

Proven on the real 360 + 560 pair:

    requires international atLeast 2026.07.27  ->  MERGED 560 assertions
    requires international atLeast 2026.08.01  ->  REFUSED
      amtv4@2026.09.1 requires international at least 2026.08.01, but this
      merge has international@2026.07.27 - the older corpus may not define
      what this pack calls

**Versions are dates, so the comparison is defined rather than assumed.**
`YYYY.MM.DD`, or `YYYY.MM.DD.N` for a further store on a date already used, is
parsed field by field - a bare date before its `.1`, and N as a number, so
`2026.12.17.10` is after `2026.12.17.9`. Anything else is **refused as
uncomparable**, not sorted. A lexicographic compare happens to order the bare
date and silently mis-orders everything else — `2026.9.1` above `2026.10.1`,
`.9` above `.10` — and "it happens to sort correctly" is not a comparison.

**An unknown requirement key is refused, not ignored**, at publish and at load.
An ignored requirement is worse than no requirement: it reads as a checked
combination and is an unchecked one. Same rule as the POSIX classes in
[REGEXP-PARITY.md](REGEXP-PARITY.md), for the same reason.

Two things a merged store must get right, since it is a legitimate base for a
later merge: the requirements its packs declared **survive the merge** (the
merged JSON starts as the base's, so they are easy to drop), and they remain
**satisfiable** — a merged store arrives as one pack under one name while
containing several, so the check looks at nested provenance too. Otherwise a
carried `requires international` would be refused by a base that contains
international.

## A run can pin its own packs, 2026-09-09

Naming the packs in a report says which assertions produced it; reproducing it
needs them back. The deployment's pins are a values file someone edits, so a run
that recorded `amtv4 2026.09.1` can only be re-run if it can ASK for that pack
rather than for whatever is loaded today:

    POST /run-post ... --form 'assertionPacks=amtv4@2026.09.1'

**`name@version` only, for a pack a configured channel serves** (changed
2026-11-09). The first version accepted the full `rvf.assertion.packs` grammar
per run, and that let any authenticated caller choose both the URI (`https:` to
any host, or `file:` on the server) and the digest - so the server would fetch
any URL, read any local file (and echo its SHA-256 on a mismatch), and run SQL
of the caller's choosing. A full spec, `uri=`, `file:` or `authHeader` in a
request is now refused with 400 by `/run-post` and `/run-post-via-s3`, and again
by the engine for a run that arrives another way. The channel's index supplies
the URI and digest, and may only point at its own scheme and host (or a host
the channel lists in `allowedHosts`). Full specs remain for the deployment's own
`rvf.assertion.packs`.

The same pipeline as a reload —
fetch, verify each digest, merge with the bundled base, prove the corpus
executes — because a per-run corpus that skipped any of those would report a
release as clean for assertions it could not run. It does **not** touch what is
serving: a pinned run is not a deployment change, and a pin whose digest is
wrong is refused with the running corpus left exactly as it was.

Proven by two full validations of one release with different pins:

    pins packOne -> packs [international-fixture, packOne], 2 findings
    pins packTwo -> packs [international-fixture, packTwo], 1 finding

and neither run executed the other's assertion. That is the check worth making:
pins that are accepted and ignored would still produce two reports.

**Cached by pin set**, access-ordered and bounded at four: the case is
re-running a handful of historical pin sets, ~800KB per corpus, and an unbounded
map keyed by request input is a memory leak a caller controls. Two resolutions
of the same pins cost one HTTP fetch.

One trap worth naming: the run takes its store AND its assertion source from the
same `Corpus`. Asking the owner for the source separately would execute one pack
set while selecting assertions from another — a report describing neither.

## Drift is reported, never applied, 2026-09-09

`ci/pack_update_check.py`, run by `az/azure-pipeline.pack-check.yml` on a daily
schedule. Two GETs, no download, no cluster access:

    in sync     amtv4 2026.09.1 (sha256:59bc84a96f58777b...)     -> exit 0, quiet
    DRIFT       amtv4: loaded 2026.09.1 sha256:0000...,
                published v1.5.5 sha256:59bc84a9...              -> exit 1

The failed build IS the notification. Applying the update stays a values-file
change plus a `POST /assertions/packs/refresh`, because a server that follows a
channel is `latest` by another name.

**Compared on digest, not version.** A version is a label someone types; a
digest is what would execute. Same version with different bytes is exactly the
case a pin exists to catch, and it is reported as drift.

**The registry needs no invented format**: GitHub's release API carries
`digest: "sha256:..."` per asset, so the check reads the tag as the version and
the asset digest as the comparison. That shape is pinned in the selftest against
a *recorded real* response, not a hand-written fixture.

Two kinds of drift, and only one needs this tool. CONFIGURED-but-not-loaded the
server answers itself as `pendingRefresh`, since it knows both sides; this
reports it rather than re-deriving it. PUBLISHED-but-not-pinned the server
cannot know - a pinned digest is all it has - and that is what this adds.

An unreachable side is reported as **"nothing was compared. This is not 'in
sync'"** and fails. A private registry with no token answers 404, and a check
that read an unreachable registry as agreement would go green for exactly as
long as the token stayed missing.

The pack mapping ships EMPTY, deliberately: no deployment pins a pack today and
`aehrc/rvf` has no readable release, so a mapping would fail the job nightly for
a reason nobody can act on - and an always-red schedule is one everyone learns
to ignore. Set `packAssets` to `amtv4=amtv4-pack.json` the day the pack is
published. **The ADO definition does not exist yet**; creating it needs the YAML
path registered against `catchup-upgraded` and the `ncts-release` variable group
granted to the new pipeline.

**The pack itself is not committed here, and must not be.** This repository is
public; the AMT assertions are not. That is not a hypothetical constraint - the
SQL and the 200 assertion names were briefly committed here on 2026-09-07 and
had to be purged from history. The pack lives at `/data/work/amt-pack.json` on
the build host and belongs in `aehrc/rvf` beside the scripts it was built from.

### Publishing it, when someone decides to

    # in a checkout of aehrc/rvf, from the AMT scripts and manifest
    publish_store.py --scripts testscripts/scripts/amtv4 \
                     --manifest-root testscripts \
                     --prerequisites <rvf>/duck/prerequisites \
                     --ddl <rvf>/duck/create-tables-mysql.sql \
                     --no-derive-uuids --out amtv4-pack.json
    sha256sum amtv4-pack.json          # this is what gets pinned

Attach it to a release in that repository, then point a deployment at it:

    rvf.assertion.packs=name=amtv4;version=<tag>;uri=<asset url>;sha256=<hex>

and `POST /assertions/packs/refresh`. The corpus overlay on the shared volume
and the private-image-layering plan both stop being necessary at that point.

Not done here on purpose: publishing requires a branch on a private repository,
which is a decision rather than a step.


## Publishing: GitHub Actions in the private repo, 2026-09-09

Decided shape, matching what `ci/pack_update_check.py` already reads: a workflow
in `aehrc/rvf` builds the pack and attaches it to a **GitHub release**, whose
asset API carries a `sha256:` digest per asset - so the pin, the drift check and
the engine's verification all use the registry's own number rather than one
recorded beside it.

What that workflow needs, all of it known:

* `publish_store.py` plus `rvfsql.py`, `amtv4.py`, `procedures.py` and
  `manifest.py` - they live there already;
* **sqlglot**, which is the only dependency (`pip install sqlglot`); the
  publisher refuses to run without it rather than emitting untranspiled SQL;
* `pre-requisites.sql` and `create-tables-mysql.sql`, which live in THIS public
  repo under `duck/` - fetch them at a pinned tag rather than vendoring, so the
  pack cannot silently be built against a different DDL from the engine's;
* `--pack-name amtv4 --pack-version <date> --requires international:atLeast=<date>`
  (§"A pack can say what it needs"), and the corpus manifest must declare
  `pre-requisites.sql` as `category="resource"` or the INCUMBENT engine cannot
  run those assertions at all - see PLAN §3.6a, which cost 192 incomplete
  assertions to learn.

Nothing here needs a token beyond the workflow's own `GITHUB_TOKEN`: the release
is in the same repository as the scripts. Consumers need a read token only while
the repo is private, which is the `authHeader` a pin already supports - by
reference to a secret, never as a URL parameter.

**The international corpus is a different question**, and it is open rather than
answered: today it is the store baked into the image and always the merge base,
which is what stops a pack set silently dropping it. That also caps what a
per-run pin can reproduce. The fork - publish it as a replaceable pack, or leave
it bundled and reproduce old reports by image tag - is written out in
PLAN §3.12 with the tradeoff, because it trades a load-bearing invariant either
way and is not mine to settle quietly.

## The reload proves the corpus EXECUTES, 2026-09-08

Digest verification proves a pack is what was approved; the merge proves two
packs can be combined. Neither proves the combination runs. A pack's SQL can
call a macro its base defines, and the base can stop defining it - which is not
hypothetical, because a publisher change dropped `substring_index` and four
international assertions died with "Scalar Function with name substring_index
does not exist". Inside one store a test caught that. Across packs fetched at
runtime, nothing would have: the swap would succeed and the assertions would
fail hours later, in a validation, as findings that never appeared.

So `reload` applies the merged store to a throwaway in-memory DuckDB with EMPTY
tables in the shapes it declares, and executes every assertion. **560
assertions verify in 2.15s; the whole reload is 3.0s.** On any failure the swap
does not happen and the previous corpus keeps serving.

Three things it has to reproduce about production, each of which it got wrong
first and each of which is now commented where it matters:

* **`resource` assertions run FIRST**, as `DuckDbValidationService` runs them.
  They build the shared intermediate tables the rest select from, so in store
  order four real assertions fail on a table nothing had created.
* **All three release schemas exist** - prospective, previous, dependency. An
  assertion may mix statements that read the previous release with statements
  that do not; with no previous schema the binder skips the first kind and the
  rest fail on a temporary table the skipped statement would have built.
* **A skip is not a failure.** An assertion needing a release the check does
  not supply is skipped by the binder, exactly as production skips it when no
  previous release is configured.

What it deliberately does NOT catch is anything data-dependent. With no rows,
`mapGroup = ''` against a SMALLINT never evaluates its cast and passes here -
and that exact assertion errored in production for years. Empty tables answer
"is this corpus coherent"; a real release answers "is it correct", which is
`AssertionCorpusDigestTest`'s job against a committed fixture at build time.
Two questions, two checks: conflating them would make this one slow enough to
skip.

### A production behaviour this surfaced

An assertion that mixes previous-release-dependent statements with independent
ones does not cleanly skip when no previous release is supplied - it FAILS,
because the later statements reference a temporary table the skipped statement
would have created. `component-centric-snapshot-description-active-inactive-term-match.sql`
is one. Runs in this configuration report it as an execution error rather than
as not-run.

Still to build: publishing the AMT pack from its own repository.

## The publisher was not in git, 2026-09-15

Setting up the publishing workflow found the thing that has to happen first.

`publish_store.py` as run - the one that built the store now deployed, with
`--pack-name`, `--pack-version`, `--requires` and the `pack` block the engine
reads - existed ONLY as loose files in `/data/work/duckpub` on one workstation.
`aehrc/rvf@rvf-duck` carried a version with no pack support and an `rvfsql.py`
183 lines behind, and `amt_manifest.py`, `amt_wire.py` and
`amt_manifest_selftest.py` were in no repository at all.

A workflow cannot check out a script that is not committed, so this blocked the
whole task. Committed verbatim as `cca33ac` on `rvf-duck`, with four selftests
passing (amt_manifest, procedures, materialise, structural).

**Answered 2026-09-15: the invocation is reproducible.** The 560-vs-360 gap was
not the publisher. `/data/work/corpus-scratch` is a working copy with the AMT
corpus WIRED INTO IT - 371 script entries committed, 571 on disk, `scripts/amtv4/`
untracked - so building from it publishes both corpora at once. Building from a
clean export of the same ref reproduces the deployed store exactly:

    publish_store.py \
      --scripts       <clean checkout of the SI assertions at the pinned ref>/scripts \
      --prerequisites <dir containing pre-requisites.sql> \
      --ddl           duck/create-tables-mysql.sql \
      --manifest-root <that checkout> \
      --pack-name international --pack-version 2026.07.27

giving `sha256:d6f0a930e8acd55f...` and 360 assertions - byte-identical to the
deployed store in every field except `corpusRef`, which is empty only because a
tar export is not a git checkout.

Two things that invocation reveals, both of which the workflow has to respect:

* **`pre-requisites.sql` is not in the SI corpus at all.** It is untracked in
  every working copy and committed in `aehrc/rvf` under
  `testscripts/pre_requisites/`. So the INTERNATIONAL pack's prerequisites come
  from the AMT repository - an unobvious cross-dependency, and the reason a
  clean SI checkout alone cannot build the store ("no *_active tables found").
* **The DDL comes from this public repository**, `duck/create-tables-mysql.sql`,
  which is why the pack must be built against a pinned tag of it rather than a
  vendored copy: a pack built against different DDL from the engine's is a pack
  whose `tableColumns` describe tables the engine does not create.

The gates the workflow should run, in order, once that is settled:

* `assertion_lint.py` - every assertion can structurally report a finding
  (already a workflow in `aehrc/rvf`, and already gating);
* `publish_store.py` - precompilation failures are non-zero and refuse to write;
* `verify_store.py` - the serialised store still binds to what `prepare()`
  produces;
* an execution pass against an EMPTY release built from the store's own
  `tableColumns`, which proves each assertion RUNS rather than merely
  transpiles - the failure that otherwise arrives hours later as an assertion
  reporting nothing. Written and working against the bundled store: 350 of 360
  execute, and the 10 that do not are harness gaps (an incomplete `qa_result`,
  the `ports` macros, and result tables an earlier assertion creates), not store
  defects. It needs finishing before it can gate.

## Merged, 2026-09-15

`aehrc/rvf#37` is in. What landed: the publishing workflow with five gates, the
three previously-unfireable assertions fixed, two v3 translations retired, 25 new
v4 box assertions, and fires/does-not-fire cases for 226 of 227 assertions run on
both engines.

**Production impact, measured before merging rather than after.** As first
written the new assertions cost **1,647.6s** on MySQL - 27.5 minutes added to the
AMT phase, for assertions that report nothing. The cause was
`isActiveMemberOf_cr_refset`: a stored FUNCTION, called once per candidate row
inside a correlated EXISTS over the closure, which MySQL cannot plan through. The
same expression costs 3.7s on DuckDB, so the DuckDB timing was no guide
whatsoever. Rewritten as joins against `simplerefset_active`, which is indexed on
both columns it needs: **53.5s**, zero stored-function calls left in the set, and
the four worst went from 355/346/335/317s to 0.4/0.3/0.2/0.1s.

Measured on the AU 20260731 release loaded into MySQL 8 with the real
pre-requisites applied, whose transitive closure came to 8,873,080 rows -
identical to DuckDB's, which is a parity check worth having in its own right.

All 26 added or repaired assertions report ZERO findings on that release on both
engines, so no new nightly failures.

**Three CI faults the first real runs found**, none of which local verification
could have: the engine repo has no `main` branch and the DDL lives only on
`catchup-upgraded`; a backslash continuation inside a single-line YAML scalar
folded to an escaped space and made `pack_cases` print its usage; and the publish
workflow's A/B still pointed at a unix socket the service container does not
expose while comparing only one prefix, so the publish gate was weaker than the
pull-request gate.

**Two allowlists, both self-expiring.** `uncoverable-assertions.tsv` holds the
one assertion no fixture of this size can satisfy - it asserts a distribution
statistic as exact equality. `known-engine-divergences.tsv` holds the two
maximum-length assertions, which differ because MySQL declares
`description.term` as VARCHAR(333) and cannot hold a value that breaches a 2048
character limit. Both files fail the build if an entry stops applying, because an
entry nobody re-reads reads as a checked fact and is an unchecked one.

**Correction, later the same day.** The paragraph that stood here claimed RVF
truncates descriptions in production. It does not, and the diagnosis was
backwards. The DDL RVF ships is `varchar(4096)` with a 333-BYTE INDEX PREFIX,
`key idx_term(term(333))`. Our own `duck/create-tables-mysql.sql` transcribed
that prefix as a 333-character COLUMN when the file was added in `84807523` -
DuckDB has no index prefixes, so the prefix was dropped and its number landed on
the column. The A/B built its MySQL from our copy, so it truncated, and the
divergence was ours.

A second artefact hid behind it: the case mutated the term with `||`, which MySQL
reads as logical OR once `sql_mode` is cleared, so the term became `'0'` rather
than 2049 characters. With the column restored and the mutation using `CONCAT`,
the description assertion agrees on both engines.

One genuine divergence remains: a 4097-character text definition cannot exist in
a `varchar(4096)` column, so that assertion cannot fire on MySQL and does on
DuckDB. MySQL enforces the same limit earlier, at import.

## Changing the AMT assertions, end to end, 2026-09-16

The routine case: assertions are added, changed or removed, and the server has
to start running them. Every step below is a command someone runs, not a
description of intent.

**1. Change the SQL** in `aehrc/rvf` under `testscripts/`. Pushing it runs
`assertion-tests.yml`, which builds a pack from the corpus and then, on that
pack: executes every assertion, checks each covered one FIRES on a fixture
broken exactly one way and is SILENT on the valid fixture, and A/Bs every
translation against MySQL. Merge on green. Five assertions that could not report
what they were named for were caught here, and all five were silent on real
release data - which is how a dead check hides.

**2. Publish.** Dispatch `publish-pack.yml` with the new `packVersion`,
`requiresInternational` and `engineRef`. It re-runs the same four gates and cuts
a release carrying the pack and its digest. The digest is reproducible: building
the pack locally from the same corpus with the same arguments produces the same
`sha256`, which is what makes the release's identity checkable rather than
asserted.

**3. Move the pin.** In the deployment's values:

    assertionPacks:
      - name: amtv4
        version: "2026.09.2"
        uri: "https://api.github.com/repos/aehrc/rvf/releases/assets/<id>"
        sha256: "sha256:<digest from the release>"
        tokenSecret:
          name: rvf-assertion-pack-tokens
          key: github-pat

The asset id comes from `gh api repos/aehrc/rvf/releases/tags/amtv4-<version>
--jq '.assets[0].url'`. It is the API asset URL, not the browser download URL:
the browser URL is not fetchable with a token.

**4. Swap it in** with `POST /assertions/packs/refresh`. That re-fetches, checks
each digest BEFORE parsing, merges with the corpus in the image, proves the
merged corpus executes, and only then swaps. Any failure - wrong digest, moved
asset, a pack redefining a base macro - leaves the previous corpus serving and
says which. No pod restart, and a restart is not a way to skip it: configured
packs load on first use too.

**5. Confirm** with `GET /assertions/packs`: name, version, digest and assertion
count per pack. This is the question a report used to be unable to answer.

**6. Validate.** The nightly asks for the `amtv4` group as it already does. With
227 AMT assertions the SQL total should read 452 rather than 425; the floors move
only once a run has been observed, because they are measured, not guessed.

To re-run an OLD report, pin per run instead of changing the deployment:
`POST /run-post -F 'assertionPacks=amtv4@<old>'`, through a configured channel
(`assertionChannels`) that still lists that version. Same verification, and it
does not touch what is serving.

### What this replaces

Today the AMT assertions reach the server as a hand-staged directory on a shared
volume - `/app/releases/amt-corpus`, with a `store.json` republished from the
combined corpus and both api and worker pointed at it. That is mutable state
outside git with no digest, which is why `minSqlAssertions` exists: with the
overlay gone the report looks entirely healthy at 225 SQL assertions instead
of 452.

**The pin and the overlay are mutually exclusive, not additive.** The staged
store already contains the 200 amtv4 assertions, so a pinned `amtv4` on top
redefines keys the base already holds and `DuckStorePacks.merge` refuses it with
a 409 listing every conflict. Cutting over means dropping the
`assertionResourceLocalPath` override and both `RVF_DUCK_STORE` vars in the same
change that adds the pin, so the image's corpus is the base again.

### Still needed before step 3 can run

A PAT with `Contents: read` on `aehrc/rvf`, in a Secret the chart can name.
`AssertionPackFetcher` takes the `Authorization` header from configuration and
never from the URL, so the token has to exist somewhere the pod can read: one
key under the deployment's existing Vault path, surfaced as
`rvf-assertion-pack-tokens`.

## Packs declare their own groups, 2027-01-02

**Why the 2026-09-17 pin was rolled back.** The nightly asked for `amtv4` and
got HTTP 412. All 586 assertions had loaded with the right digests, but a pack
carried assertions and their keywords and nothing else: group DECLARATIONS came
only from the corpus's `groups.xml`, and with the pin in place the corpus was
the image's, which has never heard of `amtv4`. So the pack could only ever be
used on top of a staged corpus whose `groups.xml` already declared its group -
and on top of the staged store the merge refused it. The pack mechanism could
not replace the hand-staged corpus at all.

**The store format.** Two optional sections, each an array of the XML
element's attributes, `name` included:

    "groups":   [{"name": "amtv4", "includeStandaloneCategories": "amtv4"}],
    "policies": [{"name": "...", "assertionUuids": "..."}]

`formatVersion` stays 1. A store without them - every store published before,
the bundled one included - still loads and takes its groups from the corpus's
`groups.xml`/`policies.xml` exactly as before. Attributes are the ones
`AssertionGroupImporter` reads; anything else is refused at load and at publish,
for the same reason as an unknown `requires` key. Published with
`publish_store.py --groups corpus/groups.xml [--policies policies.xml]`, which
`publish-pack.yml` now passes for the group `amt_wire.py` writes.

**The digest covers them**, as a fifth section present only when the store
declares groups, so no existing store's identity changed. A rule decides which
assertions a named group runs: the same SQL under a different rule is a
different store.

**The merge** (`DuckStorePacks.merge`) unions groups and policies BY NAME:

| case | outcome |
|---|---|
| a pack adds a group no one else declares | added |
| the same name, identical definition | fine - a combined-corpus pack restates the base's |
| the same name, a different definition | **refused**, naming both packs and the attributes that differ |
| a group names a policy nothing in the merge declares | **refused** - the rule would silently select nothing by it |

A pack's assertions may still JOIN another pack's group through their keywords,
as they always could in a combined corpus - that is the rule applied, not
changed. What a pack may not do is change the rule, because that changes which
of the OTHER pack's assertions its users run.

**The base's groups are the corpus's.** The bundled store declares none, so
before merging, `DuckAssertionService` attaches the corpus's `groups.xml` and
`policies.xml` to the base as its declarations. Without that, a merged store
declaring only `amtv4` would replace every international group. The base's
identity is taken before attaching: its digest never covered groups.

**Lookup serves declared groups, empty or not.** `getAssertionGroupByName` used
to answer only for a group that selected at least one assertion, so
`loinc-authoring` - declared in `groups.xml` with no rule - was refused with 412
on DuckDB while MySQL, which creates every declared group, accepted it. An
undeclared group is still unknown and still 412, now with the message in the
body (it used to arrive empty). `GET /groups` lists declared groups, as MySQL
does.

**A per-run pin is checked against its own corpus.** `/run-post` and
`/run-post-via-s3` check groups against the corpus the run will execute, pins
included, so `amtv4@<version>` on a deployment serving no amtv4 is accepted when
that version declares the group. The corpus is built exactly as the worker
builds it and cached by pin set. A pin that cannot be resolved is now a 400 at
submission rather than a failure on the worker.

**Proven end to end** on the AMT fixture (`SnomedCT_RegressionTest_20130731`
over `_20130131`), groups `amtv4 AustralianEdition file-centric-validation
component-centric-validation release-type-validation loinc-authoring`:

    staged  rvf.duck.store = combined store (588), corpus = combined, amtv4 in its groups.xml
    pack    bundled store (362) + amtv4 pack (226, declares amtv4), corpus = the image's

    staged  COMPLETE run=504 failures=442 warnings=2 incomplete=0
    pack    COMPLETE run=504 failures=442 warnings=2 incomplete=0
    453 SQL assertions each, 226 of them amtv4; every assertion agrees on
    status, failure count and its first 100 instances

The same pack on the current production code answers 412 for `amtv4` and for
`loinc-authoring`; on this code, 201.

### Cutting over

0. Production's channel index (asset `567877996`) is a 404, so no
   `amtv4@<version>` resolves there (next section). Until step 3, the current
   asset `898862918` works on the current image. Its id holds unless the OLD
   workflow publishes again (the new one no longer touches it), but it lists
   nothing published after 2026.12.17.1.
1. Merge the engine change; deploy the image. It reads the index at its fixed
   address; an older image gets 415 from that address.
2. Merge the publisher (`rvf-duck`) and then the workflow (`main`) changes in
   `aehrc/rvf` - the workflow passes `--groups`, which an older publisher
   rejects. Dispatch `publish-pack.yml`; the summary must show `declares
   groups: amtv4`.
3. In the deployment's values, in ONE change: remove
   `env.assertionResourceLocalPath` and both `RVF_DUCK_STORE` entries, set
   `assertionPacks` to the new version, and set the channel's `index` to the
   fixed address (the publish in step 2 creates the `pack-index` branch). The
   pin and the staged overlay remain mutually exclusive, so they must not
   coexist for even one sync.
4. `GET /assertions/packs` shows `international` and `amtv4`; `GET /groups`
   shows `amtv4` with its assertion count. The nightly's SQL floor is unchanged:
   the merged corpus is the same 588 assertions the staged store held.

## The channel index has a fixed address, 2027-01-02

**What was wrong.** `publish-pack.yml` kept the index as the asset of a release
tagged `amtv4-index` and replaced it on every publish with `gh release upload
--clobber`, under a comment saying the URL never changes. It does: a release
asset cannot be rewritten in place, so `--clobber` deletes it and uploads a new
one with a new id. Deployments name the index by that id
(`.../releases/assets/567877996`), which has answered 404 since the 2026-12-18
publish, so every `amtv4@<version>` pin failed to resolve.

**Where it lives now.** A file on the `pack-index` branch of `aehrc/rvf`,
committed by the workflow, read through the contents API:

    https://api.github.com/repos/aehrc/rvf/contents/amtv4-index.json?ref=pack-index

A branch name and a path are the address, so republishing adds a commit and the
URL stays. Same host as the packs, so the channel needs no `allowedHosts`; same
token (`Contents: read`); served fresh (`max-age=60`, private).

**The one engine change is the Accept header.** The contents API returns the
file only for `application/vnd.github.raw`: `application/octet-stream` is a 415,
and no Accept returns metadata. A release asset is the reverse, returning the
bytes only for `application/octet-stream` and metadata for anything else,
lists and q-values included. Both were checked against `api.github.com`, and no
single header works for both. `AssertionPackFetcher.acceptFor` therefore sends
`vnd.github.raw` to a `/repos/{owner}/{repo}/contents/...` path and
octet-stream to everything else.

Considered and not taken:

| option | why not |
|---|---|
| keep the release, update the asset in place | the API cannot; it only renames or relabels an asset |
| `/releases/tags/amtv4-index`, resolved by the engine | the engine would have to parse release metadata to find an asset: GitHub release logic inside the fetcher, for an address the contents API already gives |
| `github.com/.../releases/download/amtv4-index/amtv4-index.json` | 404 with a token on a private repository |
| `raw.githubusercontent.com/aehrc/rvf/pack-index/amtv4-index.json` | works with the bearer token and needs no Accept change, but it is CDN-cached (`max-age=300`), so a version just published would not resolve for up to five minutes. It is also a different host from the packs, so every channel would need `allowedHosts: api.github.com`, which the chart does not render |

**The bogus `index` version.** `pack_index.py` listed every release tagged
`amtv4-*`, the index's own release included, so the index offered a version
called `index` with 0 assertions. A release now counts only if its asset is a
pack (it has a `pack` section). The old `amtv4-index` release is no longer
written and can be deleted once no deployment names it.
