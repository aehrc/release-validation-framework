# RVF on AKS — handover

For the person applying this to a real cluster. Everything here was prepared and
tested off-cluster; nothing in it has been applied to AKS, and the parts that
cannot be proven without a cluster are marked as such rather than implied.

Written 2026-09-03 against `catchup-upgraded`.

---

## 0. It is deployed and running

**As of 5 September 2026 this is live on `ncts-k8s-cluster`.** The sections
below were written before there was cluster access and describe steps that have
since been carried out; they are kept because they explain *why* each piece is
shaped as it is.

    console      https://ncts-rvf.australiaeast.cloudapp.azure.com/
    swagger      https://ncts-rvf.australiaeast.cloudapp.azure.com/swagger-ui.html
    namespace    rvf on ncts-k8s-cluster
    deployed by  ArgoCD application `rvf-duckdb`, chart 0.2.6 from nctsacr
    image        nctsacr.azurecr.io/aehrc-rvf/release-validation-framework

**Proven end to end**, not inferred. A validation submitted through the console
returned 62 assertions run, 1 failure, 1 warning, 2 incomplete. The same run via
`ci/smoke_test.sh` exercises Keycloak, the gateway, ActiveMQ, KEDA starting a
worker from zero, and DuckDB. See §5.

**Authentication works in both modes**, which took two corrections. A browser
gets the Keycloak login. A machine sends `Authorization: Bearer` from
`client_credentials`. Forged `X-AUTH-*` headers are refused - checked again
after every change, because RVF trusts those headers absolutely. See §6.

### What is still open

| # | do | detail |
|---|---|---|
| 1 | ~~enable ADO definition 66~~ | done, then superseded: the nightly runs in def 42 `daily-rvf`'s RvfStage (job RunRvfDuckdb, `rvf_engine_daily=duckdb`). 66 carries no trigger now, so enabling it only allows a manual re-validation of one daily-rvf run |
| 2 | run the **cross-node** check | §5a. Everything else is proven; this one needs a deliberate look at which node each pod is on |

**Split API and worker is the decided shape** (5 September). The single-container
alternative in `k8s/README.md` is not being taken; that section is kept as the
record of why the split was chosen rather than as an open question.

**The nightly needs no storage credential.** It sends the release in the
request to `/run-post` rather than staging it into the job store share, so
there is no storage account name, no share name and no account key anywhere in
the pipeline. The API writes the upload into the store itself, so the worker
sees it exactly as it did before.

That removed three liabilities rather than one. The share is a dynamically
provisioned PVC, so AKS generates the account and share names and both change
without warning if it is ever re-provisioned; and the key would have had to be
lifted out of a Kubernetes secret into an ADO variable, because an agent cannot
reach the in-cluster Vault that holds every other secret here. The only secret
the nightly now holds is `rvf.si.client.secret`, which it already had.

Measured through the gateway before committing to it:

    100 MB  ->  201 in  12 s
    900 MB  ->  201 in  95 s      larger than the AU edition at ~853 MB

against a 600 s request timeout, so there is roughly six times the headroom
needed. `spring.servlet.multipart.max-file-size` was raised from 1GB to 4GB at
the same time: 1GB left 147MB of headroom on the AU edition, which is one
growth spurt from a 413 at the end of a long upload.

### Keeping a previous release

Most assertions compare the release under test with the one before it, so RVF
has to hold the last published release. It currently holds:

    SnomedCT_ManagedServiceAU_PRODUCTION_AU1000036_20260831T120000Z.zip

**Each month, run ADO definition 68 `rvf-keep-release`** with `sourceDirectory`
pointed at the new release, e.g. `prod/AU_32506021000036107/20260930`. It takes
about 100 seconds. It lists the directory rather than guessing the filename,
because the release number is not predictable, and confirms afterwards that RVF
lists what it uploaded.

**Do not upload one through the console.** A single connection to the gateway
behaves like a 64 KiB receive window, so throughput falls away with latency -
about 10 MB/s from inside the region, about 1 MB/s from a laptop, which is a
quarter of an hour for an 850MB edition. Parallel connections aggregate to
36 MB/s, so it is a per-connection limit rather than bandwidth. The pipeline
does the transfer inside Azure and avoids the question.

The nightly asks RVF which kept release precedes the one it is about to
validate, so nothing has to be typed. If RVF holds nothing suitable, the run
warns and continues as a first-time release rather than failing - because that
is legitimate for a genuine first release, and the report cannot tell the two
cases apart: the assertions are simply absent, and the run is green either way.

### Things worth knowing about how it got here

* **The worker scales to zero.** A submission waits about three minutes while
  KEDA notices the queue and starts a pod. That is the autoscaler working.
* **`k8s/rvf-aks.yaml` and `k8s/rvf-gateway-auth.yaml` are superseded** by the
  Helm chart in `charts/release-validation-framework`, which is what ArgoCD
  deploys. They are kept as the readable object-by-object reference that §3
  walks through.
* **The five placeholders are filled.** Keycloak, Vault and the gateway are
  configured and working.

## 0-PR. The Argo PR is raised

**https://github.com/aehrc/ncts-argo/pull/32** - `feat/rvf-duckdb-nightly`,
adding `ncts-apps/rvf-duckdb.yaml`.

That is the mechanism for steps 2-5 below: this cluster is ArgoCD-managed, so
`kubectl apply` is not the house pattern. Reviewing and merging that PR is what
deploys this.

The Application is **pinned to commit `7ccad415`** rather than tracking
`catchup-upgraded`, because that branch is active and automated sync would
deploy every push. Bumping the SHA in a PR is the upgrade path.

Keycloak and Vault are already done - clients `rvf` and `si-rvf-client`, group
`rvf-users`, `acl_vlt_od225632/kv/data/rvf`, and the `si-rvf-client` secret as
the ADO variable `rvf.si.client.secret`. So nothing in section 6 is outstanding
except applying it and running the acceptance tests.

## 0a. Which cluster, and why

There is no cluster called `ncts-dev-k8s`. The estate is:

| cluster | resource group | 8-core pools | Argo repo |
|---|---|---|---|
| **`ncts-k8s-cluster`** | `ncts` | `large` (D8a_v4), `largespot`, `largespotv5` | **`aehrc/ncts-argo`** |
| `prod-ncts-k8s-cluster` | `ncts-prod` | `larv59b7e` (D8as_v5) x **1** | `aehrc/ncts-argocd-prod` |
| `ontoserver-dev-k8s`, `dev-terminology-k8s-cluster`, `ontoserver-prod-aks` | — | — | different product |

`ncts-argo`'s README calls `ncts-k8s-cluster` "the NCTS **development** AKS
cluster", and it manages only `clusters/ncts-cluster`.

**Target `ncts-k8s-cluster` first.** Three reasons, not one:

* `daily-rvf` already runs its ephemeral RVF job there, in the `rvf-tests`
  namespace. Replacing that pipeline means running the replacement beside it, on
  the same cluster, which is the entire point of the parallel period.
* Every fact in §0b was read from it. Nothing here has been verified against
  prod - not KEDA, not cert-manager, not the storage classes, not the ingress
  arrangement. Do not assume §0b transfers.
* It is the natural first step of the promotion path this shop already uses:
  Kargo promotes Snomio dev -> uat, and Argo has separate repos per cluster.

**The SI-facing, internet-exposed deployment is a SECOND decision, and probably
prod.** Exposing a service for SI to run releases against is not a development
concern, and it would move to `prod-ncts-k8s-cluster` via `ncts-argocd-prod`.
Worth knowing before that day:

**Worker concurrency is capped by hardware, not by KEDA.** The worker needs
8 CPU and a 16Gi limit, so it only fits a 32GB 8-core node. Dev has **one**
non-spot `large` node; prod has **one** `larv59b7e` (D8as_v5). So
`maxReplicaCount: 6` in the ScaledObject is aspirational - in practice you get
one worker, maybe two, until a pool scales out. That is fine for one nightly and
is worth saying out loud before anyone reads 6 as capacity.

## 0b. What the live cluster already told us

Read read-only from **`ncts-k8s-cluster`** - the dev cluster, see §0a -
(subscription `9a9e2788-…`, resource group `ncts`) on 2026-09-03. **None of it
has been checked against `prod-ncts-k8s-cluster`.** This closed four of §8's
questions and found four errors in these manifests before anyone applied them.

**Already there, nothing to install:**

| | |
|---|---|
| KEDA | installed since 2024-12-02 (`scaledobjects`, `scaledjobs` CRDs) |
| cert-manager | ClusterIssuer **`letsencrypt`** - note the name, not `letsencrypt-prod` |
| `azurefile-csi-premium` | present, so both PVCs are valid |
| namespace `rvf-tests` | exists, 447 days - that is where `daily-rvf`'s ephemeral job runs |

**Four things these manifests had wrong, now fixed:**

1. **The worker could never have scheduled.** The pools are
   `nctspool` (D4as_v5, 4 CPU / 16GB, **untainted, the default**), `large`
   (D8a_v4, 8 CPU / 32GB, tainted `node-type=large-production:NoSchedule`), and
   two spot pools. The worker asks for 8 CPU and a 16Gi limit, which cannot fit
   a 16GB node - so with no `nodeSelector` it would have sat **Pending forever**
   on `nctspool`. Now pinned to `large` with the matching toleration, and
   deliberately not the spot pools: an eviction mid-validation loses a
   13-minute run.
2. **The ingress annotations were the wrong family.** Every ingressclass here
   reports `controller=nginx.org/ingress-controller` - **NGINX Inc's**
   controller, not community `ingress-nginx`. The
   `nginx.ingress.kubernetes.io/*` annotations it carried are silently ignored
   by it, which would have left the default 1MB body limit quietly rejecting an
   853MB release. Now `nginx.org/client-max-body-size` and friends.
3. **The ClusterIssuer name was wrong** - `letsencrypt`, not `letsencrypt-prod`.
4. **There is no default ingress class.** This cluster runs **one nginx
   controller per application** (`ontoserver-amtv4-nginx`,
   `ontoserver-fhirpit-r4-nginx`, `llm2hse-nginx-hse`, …), so RVF needs its own
   class and controller following that pattern. Left as
   `REPLACE_WITH_RVF_INGRESS_CLASS` because it cannot be guessed.

**And one thing that changes how you deploy at all: this cluster is ArgoCD-
managed.** `argocd` has been running two years, every Application reports
`Synced`, Kargo handles promotion, and each Ingress carries an
`argocd.argoproj.io/tracking-id`. So `kubectl apply` is not the house
mechanism - these manifests should land in whatever repository drives Argo for
this cluster, as an Application. That is the owner's call, not something to work
around, and it is why §0's step 3 says "apply" only as shorthand.

**Still genuinely open:** §8's KEDA question - whether its ActiveMQ scaler
counts in-flight unacknowledged messages - is a behaviour, not a fact about the
cluster, so it still needs observing under load.

Ephemeral disk is fine everywhere for the 40Gi `emptyDir`: 124GB on the small
pools, 248GB on `large`, 992GB on `largespot`.

## 1. What this deployment is

An RVF that validates a SNOMED release using **DuckDB instead of MySQL**. Same
assertions, same report shape, no database to run. On the AU edition the full
scope — SQL, structural, Drools and MRCM — takes about **13 minutes**, against
**181 minutes** for the current `daily-rvf` pipeline.

Two pods, because the two halves want very different machines:

    rvf-api      1 replica     accepts validations, serves reports, never executes
    rvf-worker   0..6 (KEDA)   executes validations, needs 16Gi
    activemq     1 replica     the queue between them

### How a person uses it

**https://ncts-rvf.australiaeast.cloudapp.azure.com/** — the console. `/`
redirects there, and it is the front door rather than Swagger.

Upload an RF2 zip, choose assertion groups (the list comes from the server, 48
of them), watch the run, and read the findings: totals, per-phase results, and
every assertion grouped as failed, warning, skipped or passed with its message
and its first failing instances. There is a text filter and a JSON download.

The **Open a report** tab lists the runs the server holds, newest first, and
opens any of them. That needed a new endpoint - `GET /result` - because nothing
exposed what was in the job store, so a report was only reachable by someone
who had written down its run id and storage location when they submitted it.
The listing streams each report and skips the assertion arrays, so a directory
of large reports costs a few kilobytes to summarise rather than tens of
megabytes.

It is plain HTML, CSS and JavaScript inside the same image, on the same origin
as the API, so there is no second deployment, no CORS, and nothing extra to
authenticate: the gateway has already signed the browser in and injects the
`X-AUTH-*` headers. Swagger remains at `/swagger-ui.html` and is linked from
the console's Reference tab, which also documents what the phases and the
counts mean.

Proven on 5 September by driving a browser against the deployed service: 48
groups loaded, a validation submitted, and its report rendered - 62 assertions,
1 failure, 1 warning, 2 incomplete.

The split needs no code: `rvf.execution.isWorker` is RVF's own pre-existing
property and gates the JMS listener. `false` gives an API that enqueues and
never executes; `true` gives a headless consumer.

**If you would rather not run a broker and a shared volume at all**, a single
container does both halves with zero configuration — see `k8s/README.md`. That
is the honest recommendation for one nightly run; the split earns its keep when
a second concurrent consumer exists.

---


## 2. The image

Built and pushed **by CI**, ADO definition **65 `rvf-duckdb-server-image`**,
into **`nctsacr.azurecr.io/aehrc-rvf/release-validation-framework`**.

**The registry changed on 5 September**, from `ontoserver.azurecr.io`. ArgoCD
Image Updater is authenticated to `nctsacr` and to nothing else - its
`registries.conf` has a single entry - so it read `ontoserver` anonymously and
logged `unauthorized` on every two-minute cycle from the day the Application
was created. Three images were built and none was ever deployed. Publishing
where the cluster is already authenticated fixed it with no new
cross-subscription credential to hold and rotate. The `ontoserver` images are
untouched, so this is reversible.

A second gain: the `ontoserver` repository is shared with MySQL builds of RVF,
which is the only reason the engine has to appear in the tag at all. This
repository holds DuckDB builds of RVF and nothing else. The chart already
publishes to `nctsacr.azurecr.io/helm`, so the image and the chart that deploys
it now sit in one registry.

Every build writes three tags:

    :9.0.1-duckdb                     moving, within this version
    :9.0.1-duckdb-<buildId>           sortable
    :9.0.1-duckdb-<buildId>-<sha>     immutable, and what Image Updater picks

**Only the deploy branch produces those shapes.** Any other branch carries a
slug of its name - `9.0.1-duckdb-main-<buildId>-<sha>` - which cannot match
Image Updater's `allowTags` expression. Without that, a build of any branch was
a candidate to be deployed and nothing in the tag said which tree it came from.

`9.0.1-duckdb` is what the Helm chart resolves to by default, because
`image.tag` falls back to the chart's `appVersion`. So **nothing needs editing**
to get the current build.

The two suffixed tags are the same image. Pin one to deploy exactly one build:

    helm upgrade --install rvf charts/release-validation-framework \
        -n rvf --create-namespace --set image.tag=9.0.1-duckdb-<buildId>-<sha>

The **build id** leads the suffix for two reasons. It increases with every
build, so ArgoCD Image Updater can order tags chronologically - a SHA cannot be
sorted. And it links to the run that produced the image, which shows the commit,
the 340 passing tests and the full log:

    https://dev.azure.com/OD225632-NCTS-ContentAndTooling/
      OD225632-NCTS-ContentAndTooling/_build/results?buildId=<buildId>

The image also carries OCI labels - `org.opencontainers.image.revision`,
`.version`, `.source`, and `au.csiro.rvf.{engine,build-id,branch}`. So
`docker inspect` or `crane config` answers "what is running, and from which
tree" even for the moving tag, with no tag-to-commit mapping to maintain.
Checked by inspecting the built image config: all five labels are present.

Two earlier tags, `9.0.1-duckdb.6393b937dcca` (manual push) and
`9.0.1-duckdb.f405b6f2036e` (the previous CI scheme), are superseded. Ignore
them.

Nothing else in that repository was disturbed. It already held nine tags
(`production-20260818`, `known-good-*`, `drools-*`, `latest`). `latest` still
points at its 2023-05-03 image and is deliberately left alone: the repository is
shared with other RVF builds, so `latest` there does not mean "the DuckDB
engine". The registry has no webhooks, so a push cannot redeploy anything.

### Rebuilding it

Run definition 65. It resolves the version from the pom, builds the three pinned
forks from their upstream commits plus the patches in `duck/`, packages, and
pushes tagged by version and commit. `trigger: none` is deliberate - an image
push is not something a pull request should do.

It runs on a **hosted** agent, not `ncts-k8s-dedicated-pool`: build 16149 failed
there with `Cannot access ihtsdo-releases (nexus3.ihtsdotools.org)`. That agent
reaches Maven Central but not SI's Nexus. The image job needs internet and ACR,
not the cluster, and every other Maven pipeline in this project already uses the
hosted queue.

Getting a clean agent to build took fixing four things, all of which had been
invisible because the fork scripts passed `mvn -o` (offline) and so only ever
resolved from a warm local repository:

1. **`org.snomed:snomed-parent-bom` is not on Maven Central** - every version
   404s - and this project and all three forks inherit from it. A POM's own
   `<repositories>` cannot resolve that POM's *parent*: Maven reads the parent
   first, when it knows only `settings.xml`. Hence `duck/maven-settings.xml`.
2. **`snomed-parent-bom` binds OWASP dependency-check into the lifecycle.** With
   no cached NVD data and no API key it downloads the entire CVE database -
   385,855 records at the unauthenticated rate limit. That presented as a hang:
   three diagnostic runs sat at 40 minutes with no output before I attached to
   the JVM and found it 3% through the NVD feed. Now skipped explicitly.
3. **`build-query-service.sh` looked for its built jar in a hardcoded
   `$HOME/.m2` and `/data/m2`**, which on an agent is not the repository it had
   just installed into, so a successful install reported "did not install".
4. **`MAVEN_OPTS` as a pipeline variable did not reach the RVF build**, so the
   forks landed in `$(Pipeline.Workspace)/.m2` while RVF resolved against the
   agent's default `~/.m2` and reported all four artefacts missing. Every `mvn`
   call now passes `-Dmaven.repo.local` explicitly.

Verified independently of CI: **318 seconds from a completely empty Maven
repository in a non-default location**, which is what an agent does.

So the image is now genuinely rebuildable from a committed tree - the patches,
the upstream commit each script checks out, and `checkout-resources.sh` pinned
to explicit corpus and rules commits.

**The gate includes the test suite.** `runTests` defaults to true and build
16159 ran with it: **340 tests, 0 failures, 0 errors, 21 skipped**, and
testcontainers spun up real MySQL containers on the way.

Worth recording because I got it wrong first: I had this documented as
"`runTests: false`, because the suite has 14 errors without Docker". Those 14
errors are specific to the machine I develop on, which has no Docker daemon -
hosted agents ship one, so the full suite passes in CI. The earlier green builds
were queued with tests off on an assumption I had not tested.

`duck/push-image.sh` remains for break-glass use and documents the subscription,
the token dance and the tagging rules, but CI is the route.

## 3. What `rvf-aks.yaml` is, object by object

    Namespace rvf

    PVC rvf-jobs       100Gi  ReadWriteMany  azurefile-csi-premium
    PVC rvf-releases    50Gi  ReadWriteMany  azurefile-csi-premium

`rvf-jobs` is the **handoff**, and it is the whole reason the split works: the
API writes an uploaded release there and later serves a report it never
produced; a worker reads that release and writes the report. `ReadWriteMany` is
therefore a hard requirement, and Premium is deliberate — an 853 MB release goes
across it twice per run.

`rvf-releases` holds published releases so a nightly can validate against the
last one. Under the DuckDB engine this is the entirety of "RVF already has last
month's release": `previousRelease` resolves a **filename** from here.

    Deployment activemq + Service activemq       the queue
    Deployment rvf-api  + Service rvf-api        ClusterIP :8080
    Deployment rvf-worker                        no service; consumes the queue
    ScaledObject rvf-worker                      KEDA, on ActiveMQ queue depth
    TriggerAuthentication activemq-auth          reads secret activemq-credentials

**Scaling is on queue depth, not CPU or requests.** A validation runs for
minutes after its HTTP request returned 201, so anything scaling on request rate
would retire a pod mid-run. `terminationGracePeriodSeconds: 600` covers a full
edition.

### What you must create that is not in the file

1. **Secret `activemq-credentials`** with keys `username` and `password`, matching
   whatever the ActiveMQ deployment is configured to accept. KEDA reads the
   broker's management endpoint with them.
2. **KEDA itself**, if the cluster does not already run it.
3. **An ingress**, only if the API must be reachable from outside the cluster —
   see the auth section, and read it before deciding.

### Two questions only you can answer

- **The `rvf-jobs` share name.** Both PVCs are *dynamically* provisioned, so
  Azure Files generates the share name. The nightly pipeline
  (`az/azure-pipeline.nightly.yml`) has to upload the release into that same
  share, and its `jobStoreShare` parameter is a placeholder. Either bind a
  **static** share and set the parameter, or apply as-is and send back the
  generated name. This is the one thing blocking the pipeline from running.
- **Node ephemeral disk.** The worker's `/work` `emptyDir` has
  `sizeLimit: 40Gi` — two materialised editions plus spill plus an unpacked
  release. If the node SKU cannot back that, the run fails on a full disk.

---

## 4. Traps that have already cost time

**Every storage path is relative, even if it looks absolute.**
`ResourceConfiguration.normalisePath()` strips a leading `/`, so
`rvf.validation.job.storage.local.path` is always relative to the working
directory (`/app`). Setting it to `/jobs/` starts cleanly and then silently
gives each pod its own private directory: the API returns 201, the worker
consumes the message, and the run dies on `Prospective file can't be null`. The
manifest therefore sets `jobs/` and mounts the volume at **`/app/jobs`**.

**`AWS_REGION` is required to start, with no cloud storage and no Drools.**
`DroolsRulesValidationService.init()` builds an S3 client in `@PostConstruct`
and the AWS SDK refuses to construct one without a region.

**`RVF_DUCK_THREADS` must match the CPU limit.** DuckDB sizes its thread pool
from the machine, not the cgroup quota. On a 64-core node with the value unset
it starts 64 threads inside a 2-core quota: measured **674 s against 259 s**
once bounded. It is set to 8 to match `limits.cpu: 8`.

**Do not put `-Xmx` in the manifest.** Fixed 2026-09-03, and worth knowing why:
the image used to bake `-Xmx8g` into its entrypoint, and a flag on argv **beats
`JAVA_TOOL_OPTIONS`** because the launcher prepends the environment's flags and
the JVM takes the last `-Xmx`. Both manifests set the heap through
`JAVA_TOOL_OPTIONS`, so it was silently ignored — the API ran a JVM believing it
had 8 GB inside a 2Gi limit and survived only because it never grew. The image
now uses `-XX:MaxRAMPercentage=75`, so **`limits.memory` is the only knob**:
2Gi gives a 1.5 GB heap, 16Gi gives 12 GB.

**Worker memory is sized by MRCM, not by SQL.** SQL-only runs peak under 4.8 GB,
which is what the old 10Gi limit was measured against. MRCM holds the whole
722,404-concept map on the heap while building two Lucene indexes and peaks at
**11.3 GB**. Hence 16Gi. Drop back to 10Gi only if MRCM is switched off.

---

## 5. The smoke test, which is now a script and has been run

`ci/smoke_test.sh` in the RVF repository proves the whole chain against the
deployed service in one run, with no cluster access and no staged release:

    RVF_CLIENT_SECRET=... ./ci/smoke_test.sh

It sends `api-demo/SnomedCT_test1_INT_20140131.zip` - 59 KB, already in the
repository - to `/run-post`, so it needs no Azure Files share name. It checks
that forged `X-AUTH-*` headers are still refused, gets a token as
`si-rvf-client`, prints the `groups` claim, submits, waits, and reports.

Run against the live deployment on 5 September:

    1. forged headers            302   refused
    2. client_credentials        groups ['Consumers','rvf-users']
    3. /version                  {"version":"9.0.1", ...}
    4. POST /run-post            201
    5. QUEUED ... 3m30s ... COMPLETE
    6. 62 assertions run, 1 failure

That single run exercises Keycloak, the Envoy SecurityPolicy, the API pod,
ActiveMQ, **KEDA starting a worker from zero**, DuckDB, and reading the report
back through the gateway. The three and a half minutes of `QUEUED` is the
autoscaler working, not a stall.

**In CI**, map the secret from the `ncts-release` variable group rather than
passing it as an argument, which would put it in `ps` and in the log:

    env:
      RVF_CLIENT_SECRET: $(rvf.si.client.secret)

---

## 5a. The cross-node check, for when the cluster changes


Cross-node handoff is the only thing Docker Desktop could not prove, because
`hostPath` forced both pods onto one node. So test exactly that:

    kubectl -n rvf get pods -o wide          # confirm api and worker differ by NODE
    kubectl -n rvf port-forward svc/rvf-api 8080:8080 &

    RUN=$(date +%s)
    curl -X POST http://127.0.0.1:8080/run-post \
      -H "X-AUTH-username: smoke" -H "X-AUTH-roles: ROLE_USER" -H "X-AUTH-token: t" \
      -F file=@release.zip -F runId=$RUN -F storageLocation=smoke \
      -F groups=file-centric-validation -F releaseAsAnEdition=true \
      -F enableDrools=false -F enableMRCMValidation=false

    curl -H "X-AUTH-username: smoke" -H "X-AUTH-roles: ROLE_USER" -H "X-AUTH-token: t" \
      "http://127.0.0.1:8080/result/$RUN?storageLocation=smoke"

**Pass condition:** a report produced by the worker pod is served by an API
replica that never executed it. Confirm from the logs that the API shows no
`ntContainer` consumer thread and the worker shows no `nio-8080-exec` request
thread for that run.

Note the parameter spelling if you enable MRCM: **`enableMRCMValidation`**,
capital MRCM. A misspelling binds silently to the `false` default and yields a
COMPLETE report in 94 s with 62 assertions instead of 1037 — green, fast, and
validating almost nothing. The nightly pipeline now asserts against this.

---

## 6. Authentication — read this before exposing anything

**RVF has no authentication and no authorisation.** This is measured, not
inferred:

| test against a live RVF | result |
|---|---|
| `X-AUTH-token: local` | 200 |
| `X-AUTH-token: totally-made-up-token` | **200** |
| `X-AUTH-token: ''` (empty) | **200** |
| no `X-AUTH-*` headers | 401 |
| `X-AUTH-username` only | 401 |

`RequestHeaderAuthenticationDecorator` builds a
`PreAuthenticatedAuthenticationToken` out of `X-AUTH-username` / `-roles` /
`-token` and **validates none of them**. `SecurityConfig` is
`.anyRequest().authenticated()` with **zero** `@PreAuthorize`, `@Secured` or
`hasRole` anywhere in the codebase - so `X-AUTH-roles` gates nothing inside RVF.

That is not a defect to work around: it is the design. SI runs RVF behind an
identity service that sets those headers, and what follows is that service's
replacement.

Unauthenticated by design: `/version`, `/swagger-ui.html`, `/swagger-ui/**`,
`/v3/api-docs/**`. Everything else needs the three headers and nothing more.

### Decision: Keycloak in front, via oauth2-proxy

RVF is to be **internet-facing so SI can run releases against it**, which rules
out the cheap options. `k8s/rvf-gateway-auth.yaml` implements it.

    internet -> ingress-nginx (TLS) -> oauth2-proxy -> rvf-api (ClusterIP)
                                          |
                                      Keycloak (OIDC)

**oauth2-proxy sits IN the request path, not beside it.** ingress-nginx's
`auth-url` pattern would leave nginx forwarding the original request, so
translating oauth2-proxy's `X-Auth-Request-*` response headers into RVF's
`X-AUTH-*` needs a `configuration-snippet` - and snippet annotations have been
disabled by default since ingress-nginx 1.9 (CVE-2021-25742). Proxying instead
lets oauth2-proxy inject the exact header names RVF wants, with no snippet and
no cluster-wide policy change.

**Header mapping**, via oauth2-proxy's alpha config, which is the only form that
can inject arbitrary header names:

| RVF header | source | note |
|---|---|---|
| `X-AUTH-username` | `preferred_username` | |
| `X-AUTH-roles` | a `rvf_roles` claim | **must be comma separated** - RVF passes it straight to `AuthorityUtils.commaSeparatedStringToAuthorityList` |
| `X-AUTH-token` | the access token | RVF ignores it but FORWARDS it to the traceability and acceptance-gateway clients |

**Both a browser flow and a machine flow**, because SI submitting a release from
their CI cannot follow a login redirect. `--skip-jwt-bearer-tokens=true` (badly
named: it *enables* Bearer validation) accepts a Keycloak-issued JWT on the
`Authorization` header, while browsers get the ordinary OIDC cookie flow.
`--bearer-token-login-fallback=false` makes a bad token a 401 rather than a 302
to a page an API client cannot use. If SI's service-account tokens carry a
different audience, `--extra-jwt-issuers` is the flag.

**`--allowed-group=rvf-users` is not optional.** It is the *entire*
authorisation model: RVF checks no roles, so every authenticated realm user
would otherwise be able to submit runs, read every report and delete releases.
Authorisation lives at the proxy or it does not exist.

**Two things that make an 853MB upload work**, and are 413s or timeouts
otherwise: `proxy-body-size: 2g` (the nginx default is 1m, and it fails *after*
the client has sent the whole body) and `proxy-request-buffering: off`, so the
ingress does not spool hundreds of megabytes to disk before forwarding a byte.
Better still, have SI stage releases into the job store and use
`/run-post-via-s3`, which moves no body through the ingress at all.

**A NetworkPolicy** restricts `rvf-api` to the proxy, so an Ingress later
pointed at `rvf-api` by mistake does not become an open door. Note it has
deliberately no second rule: an ingress rule with `from: []` means "from
anywhere" and would silently negate the first, which looks like a policy and is
not one. If your CNI blocks kubelet probes, add the node CIDR rather than
widening it.

### Confirmed values

    issuer      https://auth.ontoserver.csiro.au/auth/realms/aehrc
    jwks        https://auth.ontoserver.csiro.au/auth/realms/aehrc/protocol/openid-connect/certs
    realm       aehrc
    hostname    ncts-rvf.australiaeast.cloudapp.azure.com
    vault path  acl_vlt_od225632/kv/data/rvf   (client_id, client_secret)

Verified against the discovery document 2026-09-03. **Note the `/auth` path
segment** - this is a legacy-path Keycloak, so the issuer is
`…/auth/realms/aehrc`, not `…/realms/aehrc`. Getting that wrong fails JWKS
retrieval and every request 401s with nothing useful in the logs.
`client_credentials` is advertised, so SI's CI can use it, and
`preferred_username` is advertised so it is available for `X-AUTH-username`.

The hostname follows the house pattern used by grafana, kargo, fhirpit and the
indexer (`<name>.australiaeast.cloudapp.azure.com`).

### What to create in Keycloak

Two clients, deliberately - see below for why they are not one.

| # | create | settings |
|---|---|---|
| 1 | client **`rvf`** | confidential, standard flow **on**, service accounts **off**, redirect URI `https://ncts-rvf.australiaeast.cloudapp.azure.com/oauth2/callback` |
| 2 | client **`si-rvf-client`** | confidential, standard flow **off**, service accounts **on**, no redirect URI |
| 3 | group **`rvf-users`** | human users **and** the auto-created `service-account-si-rvf-client` |
| 4 | mapper on both | Group Membership -> claim `groups`, full path **off** (the policy matches it as `valueType: StringArray`) |
| 5 | mapper on both | Hardcoded claim -> `rvf_roles` = `ROLE_ihtsdo-ops-admin`, type String, in the access token |

**Why two clients rather than service accounts on `rvf`:** sharing one client
means handing SI the secret that also protects the human login flow; rotating
after an SI leak would log out every person at the same moment; and every token
would carry the same `azp`, so an SI submission and a person clicking in the UI
would be indistinguishable in the logs. They also want opposite settings -
`rvf` needs a redirect URI and no service account, `si-rvf-client` the reverse.

**Why `rvf_roles` is a hardcoded String and not a role mapper.** RVF passes
`X-AUTH-roles` straight to Spring's `commaSeparatedStringToAuthorityList`, which
splits **one string** on commas. Keycloak's role and group mappers emit JSON
**arrays**, and how Envoy's `claimToHeaders` renders an array into a header is
not something to guess at. It does not matter what the value is: RVF has no
`@PreAuthorize`, `@Secured` or `hasRole` anywhere, so the header only has to be
present and non-empty - absent headers give 401. All real access control is the
SecurityPolicy's `groups` rule.

### The two secrets, and where each lives

They are consumed by different things in different places, so they do not live
together:

| secret | consumer | where |
|---|---|---|
| `rvf` client secret | the gateway's SecurityPolicy, in-cluster | **Vault** `acl_vlt_od225632/kv/data/rvf` as `client_secret`, surfaced by an ExternalSecret via ClusterSecretStore `vault-backend` |
| `si-rvf-client` secret | the nightly ADO pipeline | **ADO**, as a secret variable `rvf.si.client.secret` in the `ncts-release` variable group |

The nightly runs on an ADO agent, not in the cluster, so Vault is not reachable
to it and the secret has to be in the pipeline's own store. Add it as a **secret**
variable, not plain text.

**The nightly authenticates as `si-rvf-client`**, exactly as SI will. It fetches
a token by `client_credentials` and sends `Authorization: Bearer` - it no longer
sends `X-AUTH-*` headers at all, because the gateway injects those from the
token's claims and strips anything the client supplied. Its `rvfBaseUrl` is the
**public** URL for the same reason: it exercises the path SI takes rather than a
shortcut nobody else uses, and it keeps the NetworkPolicy tight.

Verified against the live Keycloak 2026-09-03: the token endpoint answers a
credential-less `client_credentials` request with
`401 unauthorized_client`, which is the shape the pipeline's error handling
expects, so only the client and secret are missing.

### The acceptance tests that matter

Three, and the third is the one people skip:

    # 1. anonymous is refused
    curl -si https://RVF_PUBLIC_HOST/releases | head -1
    # expect 302 to Keycloak (browser flow) or 401

    # 2. a service-account token works
    TOKEN=$(curl -s -X POST \
      https://KEYCLOAK_HOST/realms/REALM/protocol/openid-connect/token \
      -d grant_type=client_credentials -d client_id=si-rvf-client \
      -d client_secret=... | python3 -c 'import json,sys;print(json.load(sys.stdin)["access_token"])')
    curl -si -H "Authorization: Bearer $TOKEN" https://RVF_PUBLIC_HOST/releases | head -1
    # expect 200

    # 3. HEADER SPOOFING IS REFUSED - the one that decides whether any of this works
    curl -si https://RVF_PUBLIC_HOST/releases \
      -H 'X-AUTH-username: attacker' \
      -H 'X-AUTH-roles: ROLE_ihtsdo-ops-admin' \
      -H 'X-AUTH-token: anything' | head -1
    # expect 302/401. A 200 means the proxy passed the client's own headers
    # through and the whole deployment is wide open, because those three headers
    # are all RVF has ever required.

Test 3 is not paranoia: `X-AUTH-token: totally-made-up-token` returns 200
against RVF directly, measured. oauth2-proxy strips headers it sets itself, but
these are custom names, so prove it rather than assume it.

### Rejected, and why

* **ClusterIP with no ingress.** What I would recommend for the nightly alone,
  and it is what the pipeline needs - but it cannot serve SI, who are the point
  of exposing this.
* **Ingress passing `X-AUTH-*` straight through.** Every reader becomes an
  administrator.
* **Keycloak Gatekeeper / Louketo.** Archived upstream.
* **Making RVF validate the token itself.** The right long-term answer and worth
  raising with SI, since it would close the gap for every RVF deployment rather
  than ours. It is a change to `ihtsdo-spring-sso`'s contract, so it does not
  block this. Until then the proxy is a single point of failure for
  authentication, and that is worth stating plainly to whoever signs off.

## 7. The file set, and where it lives

Everything is on `catchup-upgraded` in this repository. **Nothing has been moved
for this handover, deliberately**: the ADO pipeline definitions reference
`az/azure-pipeline.*.yml` by path, and the docs cross-reference each other, so
relocating them into a `deploy/` tree would break both for tidiness alone.

### Yours to apply

| file | what it is |
|---|---|
| `k8s/HANDOVER.md` | this document - start here |
| `k8s/rvf-aks.yaml` | the deployment: PVCs, ActiveMQ, API, worker pool, KEDA |
| `k8s/rvf-gateway-auth.yaml` | Keycloak via **Envoy Gateway SecurityPolicy**, TLS, traffic policy, NetworkPolicy |
| `k8s/rvf-scaledjob.yaml` | job-per-run alternative to the worker Deployment; pick one |

### Read before deciding, do not apply

| file | why it matters to you |
|---|---|
| `k8s/README.md` | the **single-container** option: no broker, no shared volume, zero configuration. Honestly the better choice if only the nightly runs; the split earns its keep with concurrent consumers |
| `k8s/HOSTING.md` | why listener-claims-work was chosen over job-per-run, and what was rejected |
| `k8s/SCALING.md` | sizing rationale. **Superseded on memory by §4 here** - it predates the MRCM measurement and says 10Gi where 16Gi is needed |
| `k8s/rvf.yaml` | the Docker Desktop proof. Uses `hostPath`, so it cannot span nodes - reference only |

### Ours, not yours, but you will be asked about them

| file | why |
|---|---|
| `az/azure-pipeline.image.yml` | rebuilds and pushes the image; **already wired as ADO definition 65 `rvf-duckdb-server-image`** - run it, nothing to set up |
| `az/azure-pipeline.nightly.yml` | ADO definition 66: re-validates one daily-rvf run on the deployed API, manual only. The nightly itself is def 42 `daily-rvf` |
| `az/azure-pipeline.engine-ab.yml` | PR gate, runs both engines on an agent. Nothing to do with the cluster |
| `duck/build-pinned-forks.sh` | builds the three forked libraries the pom pins; CI calls it |
| `duck/push-image.sh` | break-glass manual push; documents the subscription and tagging rules |
| `duck/ROADMAP.md` | the whole plan this deployment is phase 2 and 3 of |
| `duck/NIGHTLY-PLAN.md` | where the runtime went and what is left; the source of the 16Gi figure |

### Suggested order

1. Read §1 and `k8s/README.md`, and decide **split or single container**. If
   single, most of `rvf-aks.yaml` stops being relevant and the auth layer still
   applies.
2. Create the `activemq-credentials` secret and confirm KEDA is installed.
3. Apply `k8s/rvf-aks.yaml`. Run the §5 smoke test - the cross-node one.
4. Set up Keycloak per §6, apply `k8s/rvf-gateway-auth.yaml`, run all three
   acceptance tests. **Do not skip the spoofing test.**
5. Send back the two answers in §8.

## 8. What comes back to us

1. **The `rvf-jobs` share name** (or confirmation of a static share) — this
   unblocks `az/azure-pipeline.nightly.yml`, which cannot run without it.
2. **The API's in-cluster URL**, for that pipeline's `rvfBaseUrl`.
3. **Whether KEDA's ActiveMQ scaler counts in-flight unacknowledged messages.**
   Unknown and unprovable off-cluster. If it does, queue depth stays non-zero
   for the duration of a run and scale-in never targets a busy pod. If it does
   not, the only thing preventing a worker being killed mid-run is
   `terminationGracePeriodSeconds: 600` — which covers a 13-minute DuckDB run
   but would not have covered a 23-minute MySQL one.
4. ~~Whether the node SKU can back a 40Gi `emptyDir`~~ - **answered**: 124GB
   on the small pools, 248GB on `large`, 992GB on `largespot`. See §0b.
5. **The public hostname** you give it, and the Keycloak realm and issuer URL,
   so `k8s/rvf-gateway-auth.yaml`'s placeholders can be filled in and the SI
   service-account client can be described to them.
6. **The result of acceptance test 3** - the header-spoofing one. That single
   result is the difference between an internet-facing RVF that is secured and
   one that is wide open, and it is not something we can test from here.

Once 1 and 2 are back, the nightly can run alongside `daily-rvf` and the two
reports can be compared night by night with `ci/compare_reports.py --gate`.

One caveat on that comparison, found 2026-09-02: **RVF's exported failure
instances are not reproducible.** One assertion names a different sample of
failing concepts on every run, including between two otherwise identical runs.
Failure counts and buckets are stable, so compare at count level; an
instance-level diff will show spurious differences.
