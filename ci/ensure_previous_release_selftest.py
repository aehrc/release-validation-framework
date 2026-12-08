#!/usr/bin/env python3
"""Self-test for ensure_previous_release.py.

Runs the script as the pipelines do, through its command line, with the release
server and RVF replaced by small commands over a temporary directory. The fake
RVF hashes what it actually holds, as the real one does, so every case checks
the bytes RVF would validate against, not what the script says it did.

What it pins, because each is a way to validate against the wrong release:
  - RVF is given the approved zip under the kept name, and keeps it only once.
  - A different zip under that name (SI's, or a stale one) is replaced.
  - No approved zip on the release server stops the run, and RVF is not touched.
  - A download that does not match the approved checksum is never kept.
  - An RVF that cannot report checksums stops the run.

Run: python3 ci/ensure_previous_release_selftest.py    (exit 0 = pass)
"""
import hashlib
import json
import pathlib
import shlex
import subprocess
import sys
import tempfile
import zipfile

HERE = pathlib.Path(__file__).resolve().parent
SCRIPT = HERE / "ensure_previous_release.py"
MODULE = "32506021000036107"
KEPT_NAME = f"CSIRO_AUEdition_PRODUCTION_{MODULE}-20261130T100001Z-ALL.zip"
APPROVED = b"PK\x03\x04 the 20261130 ALL zip NCTS shipped"

# A stand-in RVF: `list` prints GET /releases?detail=true for the store, hashing
# each zip; `keep <path>` copies a zip in under its own basename and logs it.
FAKE_RVF = r'''
import hashlib, json, pathlib, shutil, sys
store = pathlib.Path(sys.argv[1]); store.mkdir(exist_ok=True)
if sys.argv[2] == "list":
    if len(sys.argv) > 3 and sys.argv[3] == "names-only":
        print(json.dumps(sorted(p.name for p in store.glob("*.zip"))))
    else:
        print(json.dumps([{"name": p.name, "sha256": hashlib.sha256(p.read_bytes()).hexdigest()}
                          for p in sorted(store.glob("*.zip"))]))
elif sys.argv[2] == "keep":
    src = pathlib.Path(sys.argv[3]); shutil.copyfile(src, store / src.name)
    with open(store.parent / "keep.log", "a") as log:
        log.write(src.name + "\n")
'''


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def package(path, dates):
    rows = "id\teffectiveTime\tactive\tmoduleId\trefsetId\treferencedComponentId\tsourceEffectiveTime\ttargetEffectiveTime\n"
    rows += "".join(f"x\t{d}\t1\t{MODULE}\t900000000000534007\t900000000000207008\t{d}\t{d}\n" for d in dates)
    with zipfile.ZipFile(path, "w") as zf:
        zf.writestr("Full/Refset/Metadata/der2_ssRefset_ModuleDependencyFull_AU1000036.txt", rows)


class Env:
    def __init__(self, root, served=APPROVED, approved_sha=None, approved_status=0, names_only=False):
        self.root = pathlib.Path(root)
        self.store = self.root / "rvf-store"
        self.store.mkdir()
        (self.root / "fake_rvf.py").write_text(FAKE_RVF)
        (self.root / "served.zip").write_bytes(served)
        meta = {"isPromoted": True, "servedFilename": f"NCTS_SCT_RF2_DISTRIBUTION_{MODULE}-20261130-ALL.zip",
                "sha256": approved_sha or sha256(APPROVED), "runId": "20261130-17495", "planId": None}
        if approved_status:
            meta = {"status": 404, "detail": "Release 20261130 is not promoted and has no open release plan"}
        (self.root / "approved.json").write_text(json.dumps(meta))
        self.approved_status = approved_status
        self.names_only = names_only
        self.work = self.root / "work"
        self.work.mkdir()
        package(self.root / "package.zip", ["20261130", "20261231"])

    def keeps(self):
        log = self.root / "keep.log"
        return log.read_text().split() if log.exists() else []

    def run(self):
        q = shlex.quote
        py, rvf, store = q(sys.executable), q(str(self.root / "fake_rvf.py")), q(str(self.store))
        approved = f"cat {q(str(self.root / 'approved.json'))}"
        if self.approved_status:
            approved += f"; exit {self.approved_status}"
        args = [
            sys.executable, str(SCRIPT),
            "--package", str(self.root / "package.zip"),
            "--module", MODULE,
            "--approved-cmd", approved,
            "--download-cmd", f"cp {q(str(self.root / 'served.zip'))} {{dest}}",
            "--kept-cmd", f"{py} {rvf} {store} list" + (" names-only" if self.names_only else ""),
            "--keep-cmd", f"{py} {rvf} {store} keep {{path}}",
            "--work-dir", str(self.work),
            "--origin-out", str(self.root / "origin.json"),
        ]
        return subprocess.run(args, capture_output=True, text=True)


def expect(condition, message, done=None):
    if not condition:
        detail = f"\n--- stdout\n{done.stdout}\n--- stderr\n{done.stderr}" if done else ""
        raise AssertionError(message + detail)


def test_keeps_the_approved_zip_once_under_the_kept_name():
    with tempfile.TemporaryDirectory() as d:
        env = Env(d)
        done = env.run()
        expect(done.returncode == 0, "the first run should keep the approved zip", done)
        expect((env.store / KEPT_NAME).read_bytes() == APPROVED, "RVF holds the approved bytes", done)
        expect(f"previousRelease={KEPT_NAME}" in done.stdout.splitlines(), "names the kept zip", done)
        expect(f"previousReleaseSha256={sha256(APPROVED)}" in done.stdout, "reports its checksum", done)
        expect("previousReleaseIsPromoted=true" in done.stdout, "reports that it is promoted", done)
        origin = json.loads((env.root / "origin.json").read_text())
        expect(origin["action"] == "kept" and origin["approved"]["runId"] == "20261130-17495",
               "the origin record names what was done and where the zip came from", done)
        expect(not any(env.work.iterdir()), "the downloaded zip is removed", done)

        again = env.run()
        expect(again.returncode == 0, "the second run should succeed", again)
        expect(env.keeps() == [KEPT_NAME], "an already-kept approved zip is not uploaded again", again)
        expect(f"previousRelease={KEPT_NAME}" in again.stdout.splitlines(), "still names it", again)


def test_a_different_zip_under_the_kept_name_is_replaced():
    with tempfile.TemporaryDirectory() as d:
        env = Env(d)
        (env.store / KEPT_NAME).write_bytes(b"PK\x03\x04 SI's production zip, or a stale one")
        done = env.run()
        expect(done.returncode == 0, "a mismatched kept zip should be replaced", done)
        expect((env.store / KEPT_NAME).read_bytes() == APPROVED, "RVF now holds the approved bytes", done)


def test_no_approved_zip_stops_the_run_without_touching_rvf():
    with tempfile.TemporaryDirectory() as d:
        env = Env(d, approved_status=22)
        done = env.run()
        expect(done.returncode != 0, "no approved zip must fail the run", done)
        expect("not promoted and has no open release plan" in done.stderr,
               "the release server's reason is passed on", done)
        expect(env.keeps() == [], "nothing is kept", done)
        expect("previousRelease=" not in done.stdout, "no previous release is named", done)


def test_a_download_that_does_not_match_the_approved_checksum_is_never_kept():
    with tempfile.TemporaryDirectory() as d:
        env = Env(d, served=b"PK\x03\x04 bytes that are not the approved zip")
        done = env.run()
        expect(done.returncode != 0, "a checksum mismatch must fail the run", done)
        expect(env.keeps() == [], "the wrong bytes are not kept", done)
        expect(not any(env.work.iterdir()), "the downloaded zip is removed", done)


def test_an_rvf_without_checksums_stops_the_run():
    # An RVF without checksums is recognised by its list of plain names, so the
    # store holds one, as production's does. An EMPTY names-only list looks like
    # an empty detailed list and cannot be told apart; there the script keeps
    # the approved zip and then fails on the missing checksum, which is harmless.
    with tempfile.TemporaryDirectory() as d:
        env = Env(d, names_only=True)
        (env.store / "SnomedCT_ManagedServiceAU_PRODUCTION_AU1000036_20261130T120000Z.zip").write_bytes(b"PK SI")
        done = env.run()
        expect(done.returncode != 0, "an RVF that reports names only must fail the run", done)
        expect(env.keeps() == [], "nothing is kept", done)


def main():
    tests = [v for k, v in sorted(globals().items()) if k.startswith("test_")]
    for test in tests:
        test()
        print(f"ok  {test.__name__}")
    print(f"{len(tests)} passed")


if __name__ == "__main__":
    main()
