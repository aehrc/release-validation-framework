#!/usr/bin/env python3
"""Find the release a package was built on, make sure RVF holds the approved zip, name it.

The package says what it was built on. The Full module dependency file carries
one row per release of each module, so for the edition module the newest
effectiveTime strictly before the package's own is its predecessor:

    20260831  20260930  20261031   <- a 20261031 build: predecessor 20260930

The old step instead asked RVF for "the newest release it happens to hold". When
September had never been kept, an October build was compared against August,
and every September change was reported as a Full-file defect - 11 failures,
up to 12,508 findings each, none of them real.

The predecessor must be the RF2 ALL zip NCTS approved, never a zip of unknown
origin. The release server (ncts-indexer-server, GET .../rf2-all) answers which
zip that is: the promoted one, or, before promotion, the one the open release
plan froze. It gives its SHA-256, and RVF's GET /releases?detail=true gives the
SHA-256 of what RVF holds. So:

  - RVF already holds the approved bytes under the kept name: use them.
  - Otherwise: download the approved zip, check its SHA-256, keep it under the
    kept name (replacing whatever was there), and check RVF now reports the
    same SHA-256.
  - The release server has no approved zip: FAIL. Comparing against anything
    else would report its differences as defects, or hide real ones.

The kept name is fixed per version, CSIRO_AUEdition_PRODUCTION_<module>-<date>T100001Z-ALL.zip
by default, because RVF reads the previous release's date from the filename
(an 8-digit date followed by T<digits> or .zip). The published name,
NCTS_SCT_RF2_DISTRIBUTION_<module>-<date>-ALL.zip, would give it no date.

Last stdout lines:
    previousRelease=<name>            (empty for a genuine first release)
    previousReleaseSha256=<sha256>
    previousReleaseIsPromoted=<true|false>
With --origin-out, the release server's answer and what was done are also
written there as JSON, for the run's provenance. Exit 1 with an explanation
otherwise.

Usage (all I/O injected, so it is testable without the release server or RVF):
    ensure_previous_release.py --package <zip> --module <sctid>
        --approved-cmd '<cmd printing the release server's rf2-all JSON; {version}>'
        --download-cmd '<cmd writing the approved zip to {dest}; {version} {dest}>'
        --kept-cmd '<cmd printing RVF GET /releases?detail=true JSON>'
        --keep-cmd '<cmd keeping {path} in RVF; {path} {version}>'
        [--kept-name '<pattern; {module} {version}>'] [--work-dir <dir>] [--origin-out <file>]
"""
import argparse
import hashlib
import io
import json
import os
import shlex
import subprocess
import zipfile

DEFAULT_KEPT_NAME = "CSIRO_AUEdition_PRODUCTION_{module}-{version}T100001Z-ALL.zip"


def module_release_dates(package, module):
    """Every effectiveTime at which `module` declared its dependencies."""
    with zipfile.ZipFile(package) as zf:
        names = [n for n in zf.namelist()
                 if "ModuleDependencyFull" in n and n.endswith(".txt")]
        if not names:
            raise SystemExit(f"FAIL: {package} has no Full module dependency file, "
                             "so the release it was built on cannot be read from it")
        dates = set()
        for name in names:
            with zf.open(name) as raw:
                rows = io.TextIOWrapper(raw, encoding="utf-8")
                header = next(rows).rstrip("\r\n").split("\t")
                et, mod = header.index("effectiveTime"), header.index("moduleId")
                for line in rows:
                    cols = line.rstrip("\r\n").split("\t")
                    if len(cols) > mod and cols[mod] == module:
                        dates.add(cols[et])
    return dates


def predecessor(dates, own):
    earlier = sorted(d for d in dates if d < own)
    return earlier[-1] if earlier else None


def run_json(cmd, what):
    """Run a command that prints JSON. On failure, report what it printed: a problem body names the cause."""
    done = subprocess.run(cmd, shell=True, capture_output=True, text=True)
    if done.returncode != 0:
        detail = done.stdout.strip()
        try:
            detail = json.loads(detail).get("detail") or detail
        except (ValueError, AttributeError):
            pass
        raise SystemExit(f"FAIL: {what} failed (exit {done.returncode}): "
                         f"{detail or done.stderr.strip() or 'no output'}")
    try:
        return json.loads(done.stdout)
    except ValueError:
        raise SystemExit(f"FAIL: {what} did not return JSON: {done.stdout.strip()[:300]!r}") from None


def sha256_of(path):
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def kept_sha256(kept, name):
    """The checksum RVF reports for `name`, or None. Fails on an RVF that reports names only."""
    if not isinstance(kept, list) or any(not isinstance(k, dict) for k in kept):
        raise SystemExit("FAIL: RVF's GET /releases?detail=true returned names only, so it cannot say "
                         "which bytes it holds. It needs release-validation-framework#39 "
                         "(kept release checksums) deployed.")
    for release in kept:
        if release.get("name") == name:
            return release.get("sha256")
    return None


def keep_approved(a, prev, name, expected):
    """Download the approved zip, check it, and keep it in RVF under `name`."""
    path = os.path.join(a.work_dir, name)
    try:
        subprocess.run(a.download_cmd.format(version=prev, dest=shlex.quote(path)), shell=True, check=True)
        got = sha256_of(path)
        if got != expected:
            raise SystemExit(f"FAIL: the downloaded zip has sha256 {got}, but the release server "
                             f"approved {expected}")
        subprocess.run(a.keep_cmd.format(version=prev, path=shlex.quote(path)), shell=True, check=True)
    except subprocess.CalledProcessError as e:
        raise SystemExit(f"FAIL: a command exited {e.returncode} while keeping {name}") from None
    finally:
        if os.path.exists(path):
            os.remove(path)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--package", required=True)
    ap.add_argument("--module", required=True)
    ap.add_argument("--approved-cmd", required=True)
    ap.add_argument("--download-cmd", required=True)
    ap.add_argument("--kept-cmd", required=True)
    ap.add_argument("--keep-cmd", required=True)
    ap.add_argument("--kept-name", default=DEFAULT_KEPT_NAME)
    ap.add_argument("--work-dir", default=".")
    ap.add_argument("--origin-out")
    a = ap.parse_args()

    dates = module_release_dates(a.package, a.module)
    if not dates:
        raise SystemExit(f"FAIL: module {a.module} has no MDRS rows in {a.package} - wrong module?")
    own = max(dates)
    prev = predecessor(dates, own)
    print(f"package module {a.module}: releases {', '.join(sorted(dates)[-4:])}  (own {own})")
    if prev is None:
        print("no earlier release of this module: a first release, nothing to compare against")
        print("previousRelease=")
        return
    print(f"built on: {prev}")

    approved = run_json(a.approved_cmd.format(version=prev),
                        f"asking the release server for the approved RF2 ALL zip of {prev}")
    expected = approved.get("sha256")
    if not expected:
        raise SystemExit(f"FAIL: the release server's approved zip for {prev} has no SHA-256, "
                         "so what RVF holds cannot be checked against it")
    promoted = approved.get("isPromoted") is True
    print(f"approved: {approved.get('servedFilename')}  sha256 {expected}  "
          f"{'promoted' if promoted else 'not promoted, from the open release plan'}  "
          f"run {approved.get('runId')}  plan {approved.get('planId')}")

    name = a.kept_name.format(module=a.module, version=prev)
    held = kept_sha256(run_json(a.kept_cmd, "listing RVF's kept releases"), name)
    if held == expected:
        action = "already kept"
        print(f"RVF already holds {name} with the approved checksum")
    else:
        action = "kept"
        print(f"RVF holds {name} with sha256 {held}: keeping the approved zip"
              if held else f"RVF does not hold {name} with a known checksum: keeping the approved zip")
        keep_approved(a, prev, name, expected)
        held = kept_sha256(run_json(a.kept_cmd, "listing RVF's kept releases"), name)
        if held != expected:
            raise SystemExit(f"FAIL: kept {name}, but RVF reports sha256 {held}, not the approved {expected}")
        print(f"kept {name}; RVF reports the approved checksum")

    if a.origin_out:
        with open(a.origin_out, "w") as f:
            json.dump({"previousRelease": name, "version": prev, "action": action,
                       "approved": approved}, f, indent=2)
    print(f"previousRelease={name}")
    print(f"previousReleaseSha256={expected}")
    print(f"previousReleaseIsPromoted={'true' if promoted else 'false'}")


if __name__ == "__main__":
    main()
