# Changelog
All notable changes to this project will be documented in this file.

## Unreleased

### Breaking
- MySQL schema change: the `identifier_*` tables declare their columns in the RF2 Identifier file's order (alternateIdentifier first), because releases are loaded by position. MySQL binary archives (`rvf.release.mysql.binary.storage`) written before this hold the old order; remove them and let RVF repopulate them. Also drop any `rvf_*` MySQL schemas loaded before this version: a release held by schema name is reused as it is, and the merges copy its `identifier_*` rows by position.

### Added
- Optional `runChannel` parameter on `/run-post` and `/run-post-via-s3`: a caller's label for the stream a run belongs to, such as a daily build or a production release. RVF stores it in `rvf/runChannel.txt` and in the report's `validationConfig`, and gives it no other meaning. There is no default: a run submitted without one has no run channel. Values are letters, digits, `.`, `_` and `-`, starting with a letter or digit, up to 64 characters; anything else is refused with 400. It is unrelated to assertion-pack channels (`rvf.assertion.channels`).
- `GET /result` returns each run's `runChannel` and accepts `?runChannel=` to list only the runs that carry it. The filter is applied before `limit`. The listing sidecar moves to version 3, so each run's sidecar is rebuilt once from its report on the first listing after upgrade.
- The console (`/ui/`) shows run channels: an optional run-channel field on the submit form, which suggests the channels already on the server; a badge on each run in the list and the in-flight panel; a run-channel filter beside "Only runs with failures"; and a banner at the top of each report.
- RF2 file names with the optional `Edition`, `Extension` or `Derivative` scope tag after the content type, which SNOMED International plans from the July 2027 International Edition (for example `sct2_ConceptEdition_Snapshot_INT_20270701.txt`), are loaded into the same tables as the current names, by both the MySQL and DuckDB engines. A Delta file with a From-To range after `Delta` is recognised as a Delta. Without this, such files were not loaded and their assertions ran against empty tables.

### Changed
- `GET /result` is faster on a slow job store: it reads up to 16 runs' files at a time, and keeps each finished run's row in memory until its `state.txt` changes. Measured on the deployed store, a listing of 97 runs read one at a time took about 3.8 seconds.
- The console's run list draws the newest 25 runs first and loads the rest after them. Each run's groups and run id now sit under its package name instead of in columns of their own.

### Fixed
- The console's run table no longer spills out of its card: its no-wrap rules picked columns by position, and the run-channel column moved them onto the wrong ones.

## 9.0.0

### Breaking
- Update to Java 25.

## 6.5.0 / 7.0.0

### Breaking
- Upgrade to MySQL 8.

## 5.0.0

### Breaking
- Update libraries to use BOMs and remove explicit version numbers from dependencies.
- Update to Java 17.

## 3.14.0

### Breaking
- A reorganisation of the project structure to make it a simple one level with one pom.xml.

## 3.1.2

### Breaking
- MySQL schema change for the MySQL binary cache files (stored under {{rvf.release.mysql.binary.storage.cloud.path}}). Please remove these files and allow RVF to automatically repopulate the cache as needed using the new schema.
