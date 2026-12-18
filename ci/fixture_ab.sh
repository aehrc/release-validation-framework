#!/usr/bin/env bash
# The A/B, at fixture scale: both engines, per assertion, in about 50 seconds.
#
# WHY THIS EXISTS. The nightly A/B is the real cross-engine measurement, and it
# costs 40 minutes against an 892MB release on a dedicated agent. That is the
# wrong loop for asking "did this change move any assertion", which is the
# question every engine change raises. This runs the same script, the same gate
# and the same two engines against RVF's own regression fixture - 58 files, 240KB
# - so the answer arrives before you have stopped thinking about the change.
#
# No Docker, no cluster, no release download: the MySQL side is the generic
# Linux tarball run unprivileged, exactly as ci/engine_ab_stack.sh does it in CI.
#
#   ci/fixture_ab.sh                      # the default groups below
#   ci/fixture_ab.sh release-type-validation
#
# WHICH GROUPS, AND WHY NOT JUST THE THREE CATEGORIES. A category group takes
# only the assertions keyworded with that category ALONE
# (AssertionGroupImporter's default-category rule), so release-type-validation,
# file-centric-validation and component-centric-validation select 175 of the
# 360 assertions in the store at pin 0160dd2. Every multi-keyword assertion - INT, AU, US,
# mdrs, LOINC, extension-only, STANDALONE_RELEASE, the per-country ones - was
# outside the gate, and six live divergences sat there unbaselined while the
# gate passed. The default names enough groups to select all 331 assertions
# that any group in groups.xml selects; the union is what runs, so naming more
# groups costs nothing. Most of the list is there for one or two assertions
# each: LoincEdition for the LOINC ones, simplex-release for extension-only,
# standalone-release for STANDALONE_RELEASE, int-authoring for one INT,US
# assertion, and one edition per country-keyworded assertion. Of the 29 the
# groups leave out, 16 are `resource` helpers every run executes anyway, and 13
# (12 ICD-9-CM, one INT) are in no group, so no group-based run reaches them.
#
# NOT loinc-authoring, nor "every group in groups.xml". loinc-authoring selects
# no assertion in the DuckDB store, DuckAssertionService.getAssertionGroupByName
# returns null for a group that selects nothing, and the run is then refused
# with HTTP 412 ("Assertion groups requested: ... but found in RVF: ...").
# MySQL creates every group in groups.xml, empty or not, and accepts it. Naming
# it would refuse the DuckDB leg for a group that adds no assertion anyway.
#
# WHAT IT SHOWS TODAY (2026-12-17, the default groups, pin daee4e8):
#
#   both     run=400  SQL 349  ARCHIVE_STRUCTURAL 51  failures 372
#   400 joined, 400 identical, 0 divergent
#
# Both legs load both releases and find real failures. The empty MySQL leg this
# header used to describe was an LF-only fixture read by the CRLF loader; the
# fixture is CRLF now, and pack() below still normalises any LF file. The 7
# divergences the wider groups first exposed (398 joined, 391 identical at pin
# 0160dd2) were one DuckDB defect (a trailing space that PAD SPACE hides on
# MySQL) and six assertions MySQL abandoned mid-run on an error. The pin bump to
# daee4e8 carries the upstream fix for each, and their baseline entries are
# retired (ci/known-fixture-divergences.json, ci/known-engine-divergences.json).
set -euo pipefail
cd "$(dirname "$0")/.."

# NOT named GROUPS. That is a bash builtin array holding the caller's group
# IDs, assignment to it is silently ignored, and "$GROUPS" then expands to a
# gid - which RVF answers with HTTP 412 and no explanation. It cost this
# project a run once already; ci/README-engine-ab.md records it.
DEFAULT_GROUPS="release-type-validation file-centric-validation component-centric-validation
  InternationalEdition AustralianEdition USEdition LoincEdition standalone-release
  simplex-release int-authoring BelgianEdition SwissEdition DanishEdition
  EstonianEdition IrishEdition NorwegianEdition SwedishEdition"
ASSERTION_GROUPS="${*:-$DEFAULT_GROUPS}"
FIXTURES="src/test/resources"
PROSPECTIVE="SnomedCT_RegressionTest_20130731"
PREVIOUS="SnomedCT_RegressionTest_20130131"

mkdir -p shared-jobs/releases store/previous

# The fixture keeps Snapshot/ Delta/ Full/ one level down, under RF2Release/,
# and a release package has them directly under its root. Packing the RF2Release
# CONTENTS under a root named after the release is what makes it a package.
pack() {   # <fixture-dir> <output-zip>
  python3 - "$1" "$2" <<'PY'
import pathlib, sys, zipfile
src = pathlib.Path(sys.argv[1])
out = pathlib.Path(sys.argv[2])
base = src / 'RF2Release'
if not base.is_dir():
    raise SystemExit(f"{src} has no RF2Release directory")
crlf = 0
with zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as z:
    for p in sorted(base.rglob('*')):
        if not p.is_file():
            continue
        name = str(pathlib.Path(src.name) / p.relative_to(base))
        data = p.read_bytes()
        if p.suffix == '.txt' and b'\r\n' not in data:
            # RF2 files are CRLF, and RVF's MySQL loader says so:
            #   load data local infile ... lines terminated by '\r\n' ignore 1 lines
            # The fixture in this repo is LF-only, so that statement reads the
            # whole file as ONE line, `ignore 1 lines` discards it, and 0 rows
            # load with no error at all - 90 empty tables and every
            # previous-dependent assertion passing over nothing. A real release
            # is CRLF throughout (checked: 350 CRLF, 0 bare LF in the AU
            # edition's concept snapshot), so normalising here makes the
            # fixture a CONFORMANT package rather than papering over anything.
            data = data.replace(b'\n', b'\r\n')
            crlf += 1
        z.writestr(name, data)
print(f"  {out}  {out.stat().st_size} bytes ({crlf} files normalised to CRLF)")
PY
}

echo "=== packing the fixture ==="
pack "$FIXTURES/$PROSPECTIVE" "shared-jobs/releases/$PROSPECTIVE.zip"
pack "$FIXTURES/$PREVIOUS" "store/previous/$PREVIOUS.zip"

# A cached binary archive of a previous run's previous release would be loaded
# in preference to the zip just built, which is how an edit to the fixture can
# appear to change nothing at all.
rm -f "store/binaryArchives/$PREVIOUS.zip"

# 3g per JVM is the documented figure for this stack, and the fixture needs
# nothing like the 8g default that two JVMs plus MySQL would want.
# Judged by the causes proven ON THE FIXTURE, plus the engine-defect file -
# ci/known-engine-divergences.json holds MySQL's identifier_d procedure bug,
# which is a defect in an engine rather than a fact about a release, so it
# applies to any package with an Identifier file including this one. The AU
# baseline is deliberately NOT loaded: those causes are about real editions.
# RUN_CHANNEL: every push also proves RVF keeps a submitted run channel, which
# the release server relies on to tell daily runs from prod runs.
HEAP="${HEAP:-3g}" RUN_CHANNEL="${RUN_CHANNEL:-ci-fixture}" BASELINES="${BASELINES:-ci/known-engine-divergences.json ci/known-fixture-divergences.json}" \
  exec ci/engine_ab_stack.sh \
  --release "releases/$PROSPECTIVE.zip" \
  --previous "$PREVIOUS.zip" \
  --groups "$ASSERTION_GROUPS"
