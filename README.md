# qits-integrations-quarkus-javalib

Quarkus glue every qits service needs and no service owns. The reactor is
`eu.wohlben.qits:qits-integrations-quarkus`, with thirteen modules today:

| Module | Coordinates | What it is |
| --- | --- | --- |
| `qits-auth-core/` | `eu.wohlben.qits:qits-auth-core` | Claim checks for bearer tokens, and the one gate that turns machine enforcement on. A service authenticates only bearers. |
| `qits-arch-rules/` | `eu.wohlben.qits:qits-arch-rules` | Shared rules: platform conventions a service's own build enforces. The causation-row completeness rules, the HttpClient wrapping rule, the v7 id rule, the desk-admin parity rule, the test-profile budget, the datasource baseline, provider-state coverage, entity exposure (every domain entity reaches an operation through a DTO, plus the checked-in map that shows how), and the offline conventions for `@OfflineCapable` operations. |
| `qits-db-core/` | `eu.wohlben.qits:qits-db-core` | The database resilience baseline: `PatientPgDriver`, which holds a connection request through a cutover, and `DbRetry` for work that must survive one. Plus the entity-exposure markers `@Technical`, `@Projection` and `@Exposes` that qits-arch-rules' `EntityExposureRules` reads. |
| `qits-id-core/` | `eu.wohlben.qits:qits-id-core` | New ids: `Ids.newId()` mints an RFC 9562 version 7 UUID, time-ordered and monotonic within the JVM, and `@RandomUuid(reason = …)` declares the few calls to `UUID.randomUUID()` that must stay random. No dependencies at all. |
| `qits-environment-core/` | `eu.wohlben.qits:qits-environment-core` | The environment tier as an ambient value: `X-Qits-Environment` stamped on every outgoing REST-client request from `qits.environment` (`platform` where a deployment injects none), and `CallerEnvironment` holding the caller's tier for the receiving resource method. |
| `qits-http-core/` | `eu.wohlben.qits:qits-http-core` | Service-to-service HTTP that says who is calling: `QitsHttpClients.wrap` turns a raw `java.net.http.HttpClient` into one that opens a CLIENT span and sends `traceparent` plus `X-Qits-Caller`; REST clients get the caller header from a filter; receivers record it on the server span as `qits.caller`. |
| `qits-offline-core/` | `eu.wohlben.qits:qits-offline-core` | The server half of offline-first PWAs, opt-in per operation with `@OfflineCapable`: `Idempotency-Key` writes that run once and replay, record versions on the wire (`ETag`, `If-Match`, 412/428), changed-since reads by transaction id with tombstones, and every refusal as `application/problem+json`. |
| `qits-telemetry-core/` | `eu.wohlben.qits:qits-telemetry-core` | Telemetry export that carries a bearer: CDI `SpanExporter`/`LogRecordExporter`/`MetricExporter` beans on the upstream OTLP/HTTP builders, whose header supplier attaches the `qits` oidc client's current token on every export. |
| `qits-trust-core/` | `eu.wohlben.qits:qits-trust-core` | The platform's trust anchors as a bean: `TrustAnchors` fetches qits-certificates' CA bundle in the background with the `qits` oidc client's bearer, revalidates it by ETag, accepts only CA certificates, and hands creators `QITS_TRUST_ANCHORS=<pem>`. `PlatformTrust` trusts the platform CA in the service itself, and `WorkloadCertificate` keeps the service's own client certificate (opt-in). |
| `qits-ingress-core/` | `eu.wohlben.qits:qits-ingress-core` | What a service needs to take requests from the internet itself: TLS on 443 from the deployer's certificate files with in-place renewal, a default-deny gate that accepts every platform credential form, the docker `/token` realm, a session gate, CORS, the WebSocket bearer subprotocol, the `X-Qits-*` strip, and 421 for a foreign host. Off until the deployer hands the service the certificate (`tls: wildcard`), decided at run time. |
| `qits-public-core/` | `eu.wohlben.qits:qits-public-core` | Claims the service's public paths on qits-public (`https://public.qits.<domain>/<prefix>`): dials the public name through the internet with the workload certificate, claims what `.config/qits/public.yml` declares, and sends each request qits-public sends back, parsed and checked, to the service's own HTTP port. Off unless the service ships its claim file. |
| `qits-service-mock/` | `eu.wohlben.qits:qits-service-mock` | Recording mocks of platform services for cross-service integration tests: the generic `MockService` (stub JSON routes, record every request), plus `idp.MockIdp` adding the one thing canned JSON can't fake — key material and RS256 token minting. Test scope for consumers. |
| `qits-pact-consumer/` | `eu.wohlben.qits:qits-pact-consumer` | The consumer half of the contracts: reads providers' golden masters off the test classpath and turns a (provider state, operation) into a pact row that binds only what the consumer reads. Test scope for consumers. |

Build: `./mvnw verify`. A clone of this repo alone must build — no monorepo, no
prior `mvn install`.

---

# qits-db-core

## What it is

Two halves of one answer to the same fact: **the platform restarts its own postgres**, and a cutover
kills every connection every service is holding. Measured twice on 2026-08-11: a deployment ended
`FAILED: [JDBCConnectionException …]` while its own container was healthy, and a catalogue read
answered 404 for a repository that exists. In both cases the database was back seconds later.

| | |
| --- | --- |
| `PatientPgDriver` | Holds a *connection request* while postgres comes back. Universal — three config lines per datasource, no code. |
| `DbRetry` | Retries a *block of work* whose connection died mid-flight. Placed by hand, at read seams. |
| `DbRetry.inNewTx` | The same, for a **write**: it owns the transaction, so it can retry only the attempts that certainly did not commit. |

```xml
<dependency>
    <groupId>eu.wohlben.qits</groupId>
    <artifactId>qits-db-core</artifactId>
    <version>…</version>
</dependency>
```

The pgjdbc dependency is **provided**, never compile: every consumer already ships
`quarkus-jdbc-postgresql`, and a second copy on the classpath would make this module's pgjdbc
version a fleet-wide pin.

---

## PatientPgDriver

A `java.sql.Driver` that delegates to `org.postgresql.Driver` and retries "the database is not there
yet" until a deadline. Adoption is one line per datasource, beside the two pool lines it composes
with:

```properties
quarkus.datasource.<name>.jdbc.driver=eu.wohlben.qits.db.PatientPgDriver
quarkus.datasource.<name>.jdbc.validate-on-borrow=true
quarkus.datasource.<name>.jdbc.acquisition-timeout=15S
```

`validate-on-borrow` turns a dead pooled connection into a fresh creation *attempt*, which is what
this driver makes patient. `acquisition-timeout` keeps the Agroal waiter alive while it works. All
three or none: each one does less than it reads as without the other two.

**Held, not buffered.** The caller's thread blocks inside `connect`, before anything has executed.
Nothing is acknowledged early, nothing is queued, nothing is applied later. That is why patience here
is safe for **writes** as well as reads, where retrying an *operation* is not — a commit whose
acknowledgement was lost still happened. A request that outlives the deadline gets the real failure
and nothing has happened anywhere. Measured 2026-08-11: 6 workers, 240 calls, an 8.2s hard outage
mid-run, zero failures; the straddling calls held ~8.6s and succeeded ~0.3s after postgres accepted
again.

**What is retried, and nothing else:**

| SQLState | |
| --- | --- |
| `08*` | The standard connection-exception class — refused, unreachable, connect timeout. |
| `57P03` | "The database system is starting up." Crash recovery accepts TCP ~1.3s before it serves, so refused-only patience gives up exactly one phase early. |

Everything else is rethrown on the first attempt. A wrong password fails in ~114ms with `28P01`,
measured — the narrowness is the feature.

| JDBC property | Default | |
| --- | --- | --- |
| `qitsPatienceDeadlineMs` | `14000` | Under the fleet's 15S acquisition-timeout on purpose, so a caller sees the database's own refusal rather than a generic acquisition timeout. |
| `qitsPatiencePauseMs` | `250` | The wait between attempts. |

Set them per datasource with
`quarkus.datasource.<name>.jdbc.additional-jdbc-properties.qitsPatienceDeadlineMs=…`. Both are
stripped from what pgjdbc receives, and an unreadable value falls back to the default rather than
failing a connection while the database is healthy.

**It bounds nothing itself, on purpose.** Agroal serializes all connection creation on one executor
thread per pool (measured: peak in flight 1, with ten concurrent callers), so at most one patient
loop runs per datasource and every other caller waits in the acquisition queue under its own 15s
timeout. A semaphore here would bound something that is already single flight.

It accepts plain `jdbc:postgresql:` URLs — Agroal is handed the driver class explicitly, so there is
no `DriverManager` ambiguity and the injected `QITS_RESOURCE_*_URL` contract is untouched. For the
same reason it registers itself with `DriverManager` nowhere: instantiating it is Agroal's job, and a
global registration could shadow pgjdbc for a caller that never asked for patience.

**Watch item, native builds.** The first consumer to build native must prove that a driver class
named only in configuration still resolves in the image; reflection registration may be needed. Until
that build is green, treat native adoption as unproven.

The rule that keeps a service from shipping two of the three lines is
`DatasourceBaselineRules`, in `qits-arch-rules` below.

---

## DbRetry

One static helper, no CDI bean, no ORM dependency. It runs a block of database work and **retries
connection-class failures only**, until a short deadline. It is what `PatientPgDriver` cannot be:
patience for a connection that died *after* statements ran.

```java
// 15 seconds by default; pass a Duration for a call site that needs another.
var repo = DbRetry.call("read the repository catalogue", () -> repositories.findByName(name));

DbRetry.run("mark the deployment active", () -> { … });
```

### Where it goes, and where it must not

Wrap work that must survive a short outage — bookkeeping that runs **after** something irreversible
has already happened, and reads a caller is waiting on. The block must be re-runnable: a read is, a
write that re-reads what it touches and sets it to the same values is. **A bare `insert` is not** —
a commit whose outcome the connection died before reporting would be duplicated by a second
attempt.

It sleeps the calling thread, so on a request thread it holds the request open for up to the
deadline. Wrap the operations that need it, not every query.

### It needs the pool configured for it

`validate-on-borrow` (Quarkus default `false`) evicts a dead connection instead of handing it to a
caller. Without it this retry spends its whole deadline receiving the same dead connection.
`acquisition-timeout` (Quarkus default `5S`) bounds how long a request waits on a starved pool. Both
keys verified against `io.quarkus.agroal.runtime.DataSourceJdbcRuntimeConfig` (Quarkus 3.34.6).

The superproject's `docs/project-setup-quinoa-angular.md` carries the fleet-wide rule and the two
companion rules that go with it: a failed read is a 5xx and never a "not found", and cross-service
writes during bootstrap keep client-side retry. `db-patience-plan.md` beside it carries the
measurements.

## DbRetry.inNewTx — the same patience, for a write

`DbRetry.call` cannot help a write, and says so: a connection that died during the commit round trip
would be retried into a second write. `inNewTx` closes that gap by **owning the transaction
boundary**, which is the only position from which the outcome is knowable.

```java
var id = DbRetry.inNewTx("record the deployment", () -> deployments.record(spec));

DbRetry.runInNewTx("mark the run finished", () -> run.finish(at));
```

Every attempt is `QuarkusTransaction.requiringNew()`, so no attempt inherits the previous one's dead
connection or its rolled-back state. The `Runnable` form has its own name rather than being an
overload: `() -> repository.delete(id)` fits a `Runnable` and a `Callable` at once, and two
same-named methods would make that call site ambiguous.

### The taxonomy

| | |
| --- | --- |
| **Retry** | A connection-class failure thrown **out of the body** — the statement phase. Quarkus rolls a failed body back and never commits it, so the position is known: nothing was written. |
| **Rethrow** | Everything the transaction manager itself reports — commit, rollback, heuristic, XA. That is where the ambiguity lives. |
| **Rethrow** | Every non-connection failure, exactly as `DbRetry.call` does. A constraint violation is equally certain not to have committed, and equally certain to fail the same way on the second attempt. |

Both conditions are needed, and they are not the same condition. *The body threw it* is what makes a
second attempt **safe**. *It is a connection failure* is what makes a second attempt **worth
making**. Uncertain classifies as rethrow: a caller erroring honestly beats a double-executed write.

### The residue, which is by design

**A failure inside the commit acknowledgement is rethrown.** That one round trip is genuinely
undecidable from the client — the database may have committed and lost the answer on the way back.
Nothing here can make it safe, and this method does not pretend to.

**A rollback the transaction manager claims is not evidence**, which is the surprising half.
Measured on a real wire, 2026-08-11 (`DbRetryInNewTxTest`): killing the connection inside the commit
produces `QuarkusTransactionException: jakarta.transaction.RollbackException: ARJUNA016053: Could
not commit transaction.` — no cause, no mention of a connection. Narayana spells "the commit could
not be delivered" and "the transaction was rolled back before committing" with the same exception
type, so believing the word *rollback* there would retry exactly the write that may already be in
the database. The whole commit phase is therefore rethrown.

**A flush-phase loss is a commit-phase loss unless you make it otherwise.** An ORM flushes at commit
by default, which puts the write on the far side of that line. `entityManager.flush()` (or
`Panache.flush()`) as the last statement of the body moves it into the statement phase, where the
classification is certain. One line, and it is the difference between this helping and this
reporting.

**The retry is the whole body.** Anything in it that is not a database write — a message sent, a
file written, a counter bumped — happens once per attempt.

### Idempotent writes need none of this

A write that is idempotent by construction — an upsert, an insert on a natural key, a
set-to-a-fixed-value update — is safe under plain `DbRetry.call` no matter where the connection
died, because a second execution of it is not a second effect. **That judgement belongs at the call
site**, the only place that knows the write's shape; `inNewTx` cannot see it and must not assume it.

### What it needs

A running Quarkus application — a transaction manager — which the rest of this class does not. It
needs no *request* context, so a background worker may call it. Call it from outside any open
transaction: joining an existing one would make "a fresh transaction per attempt" a lie. A checked
exception from the body reaches the caller unchanged.

### How the claims are proved

Against a **real postgres**, through a hand-rolled TCP proxy that dies on command
(`testdb/KillableProxy`, the `StubEventsServer` bargain in fewer lines). Zonky spawns postgres from
Maven artifacts, so a clone of this repo alone still tests green with no docker. Five wire tests: a
statement-phase kill retried with the row landing exactly once, a kill before the first statement
retried, a business failure not retried and rolled back, a `COMMIT` swallowed mid-flight and
rethrown, and an outage that outlives the deadline. `DbRetryInNewTxClassificationTest` pins the
outcomes a single-resource local transaction never produces — heuristics, XA.

**The wire suite skips under root**, because zonky's `initdb` refuses to run as the superuser and the
platform's CI step containers are Alpine running as one. That is a real hole rather than a hidden
one: the wire proof runs on a developer host, the classifier's unit tests run everywhere, and this
repo's release pipeline builds with `-DskipTests` in any case.

## The entity-exposure markers

`eu.wohlben.qits.db.exposure` holds three annotations with no behaviour and no dependency, read from
bytecode by qits-arch-rules' `EntityExposureRules` (qits-1945). Every `@Entity` is a domain entity by
default and must reach a JAX-RS operation through a DTO; these say where that does not apply, or
where bytecode cannot show the path:

| | |
| --- | --- |
| `@Technical(reason = "…")` | On an entity that is plumbing — an n:n join, a storage or outbox row, bookkeeping — not product data. The reason is required and must not be blank. |
| `@Projection(of = "qits-projects:Repository")` | On an entity that is a local copy of another service's entity; `of` is `"<application>:<EntitySimpleName>"`. |
| `@Exposes({Foo.class})` | On a DTO: the entities it carries, where the analysis cannot infer the link (reflection, a generic copier, a hand-written JSON column). Never on an entity. |

All three are `RUNTIME`-retained and `TYPE`-targeted. They live here, not in qits-arch-rules, because
they are main-scope code on a service's entities while the rules are a test-scope dependency.

## What it depends on, and why so little

`jboss-logging`, plus two provided-scope dependencies: pgjdbc for the driver to delegate to, and
`quarkus-narayana-jta` for `inNewTx` to name `QuarkusTransaction`. Provided is what keeps both from
being felt — it is not transitive, so no consumer inherits a JTA it did not ask for and this
module's Quarkus version never becomes a fleet-wide pin. Every consumer of `inNewTx` already has JTA;
a consumer that only wants `DbRetry.call` or `PatientPgDriver` gets nothing new.

The alternative considered and rejected for the JTA dependency: a functional seam, an `inNewTx` that
takes a transaction runner the consumer supplies. It costs nothing in weight and everything in
correctness — the classification is only sound because *this* code owns the transaction boundary and
therefore knows a body failure was rolled back. A seam hands that knowledge back to the caller this
method exists to protect from getting it wrong.

Hibernate's `JDBCConnectionException` is matched **by
fully-qualified name**, the qits-arch-rules trick, so the consumer's ORM and this module's version
stay uncoupled and a bare clone builds with no platform registry. The JDK's own `java.sql`
connection exceptions are matched by type, and SQLState `08*` / `57P0x` plus the pool's own
acquisition-timeout wording cover the rest.

The price is qits-arch-rules': a rename in Hibernate silently un-matches. The mirror in this
module's test sources is where that surfaces first.

---

# qits-id-core

## What it is

The platform's one way to mint a new id (qits-2910). `Ids.newId()` returns an RFC 9562 **version 7**
UUID: the first 48 bits are the creation millisecond, so ids minted later sort later. A B-tree index
appends instead of scattering inserts across its pages, and an id says roughly when it was made. A
v4 id from `UUID.randomUUID()` does neither, and qits-arch-rules' `IdRules` keeps it out of new code.

```xml
<dependency>
    <groupId>eu.wohlben.qits</groupId>
    <artifactId>qits-id-core</artifactId>
    <version>…</version>
</dependency>
```

```java
UUID id = Ids.newId();
```

**Monotonic within the JVM.** The 12 bits after the version are a counter (RFC 9562 §6.2, method 1),
seeded at random in `0..0x7FF` on each new millisecond and incremented within it — or when the clock
steps back. A counter past `0xFFF` moves the timestamp one millisecond ahead. So two ids from one
JVM always compare `a < b` in minting order, by `UUID.compareTo` and as strings. Across JVMs the
order is as good as the clocks. The last 62 bits are fresh `SecureRandom` bits on every id, the
source `UUID.randomUUID()` uses, one per thread behind a `ThreadLocal`. Quarkus initialises
application classes at native-image build time, so a static `SecureRandom`, even in a lazy holder,
lands in the image heap and fails the native build (it did, in qits-2910's first release).

**No dependencies at all**: no Quarkus, no CDI, no logging. Framework-free consumers take it too
(qits-coding-agents, qits-bootstrap-cli, qits-registries-javalib).

## When to keep `UUID.randomUUID()`: `@RandomUuid`

A v7 id is not a secret: its first twelve hex digits are the clock, and the counter after them is
guessable. Where the value must stay **fully random**, keep `UUID.randomUUID()` and say why on the
method or constructor that calls it:

```java
@RandomUuid(reason = "a JWT jti is a nonce")
private String jti() {
  return UUID.randomUUID().toString();
}
```

| Keep it random for | Because |
| --- | --- |
| A secret — a token, a password, a share link | Anything guessable is not a secret. |
| A nonce — a JWT `jti`, a state or challenge value | It must not be predictable from the one before. |
| A kept prefix — the first eight characters of a UUID as a short name | A v7 prefix is the clock: ids minted in the same few seconds share it. |

The annotation covers its own method's body and lambdas, not nested or anonymous classes, and a
field initialiser cannot carry it — move the call into an annotated private method. `CLASS`
retention: ArchUnit reads it from bytecode, nothing needs it at run time.

---

# qits-arch-rules

One test-scope dependency and a short test class turn the platform's conventions into build
failures — over the service's bytecode, and over its configuration:

```xml
<dependency>
    <groupId>eu.wohlben.qits</groupId>
    <artifactId>qits-arch-rules</artifactId>
    <version>…</version>
    <scope>test</scope>
</dependency>
```

```java
@AnalyzeClasses(packages = "eu.wohlben.qits.<service>",
    importOptions = ImportOption.DoNotIncludeTests.class)
class ArchRulesTest {
  @ArchTest static final ArchTests CAUSATION = ArchTests.in(CausationRowRules.class);
  @ArchTest static final ArchTests HTTP_CLIENTS = ArchTests.in(HttpClientRules.class);
  @ArchTest static final ArchTests IDS = ArchTests.in(IdRules.class);
}
```

## CausationRowRules

Guards qits-eventstream's row stamping, whose participation is opt-in per
entity and therefore silently forgettable. Three rules: every `@Entity` either implements
`CausedRow` or declares `@Uncaused`; every entity that implements `CausedRow` lists
`CausationStamp` in its `@EntityListeners`; nothing carries `@Uncaused` and `CausedRow` at once.
Forgetting becomes a red build naming the entity; opting out becomes one reviewable line.

The rules judge types **by fully-qualified name** — this module deliberately depends on neither
qits-eventstream nor jakarta.persistence. Bytecode carries names, a bare clone builds without the
platform registry, and the two libraries' versions stay uncoupled. The contract that buys: a rename
in qits-eventstream must update the rules' constants and the fixture mirror in this module's test
sources, where the drift surfaces first.

## HttpClientRules

Guards qits-http-core's wrapping, which a service can forget as quietly as a causation row: a raw
`java.net.http.HttpClient` sends no `traceparent` and no `X-Qits-Caller`, and the receiver's span
simply loses its parent. One rule, `rawHttpClientsAreWrappedOrDeclared`: no class may call
`HttpClient.newBuilder()` or `HttpClient.newHttpClient()` unless its nest also touches
`QitsHttpClients` (inject it and `wrap(...)` the client) or its top-level class carries
`@RawHttpClient(reason = …)` — the written opt-out for external hosts and OTLP exporters.

A construction in a lambda, an anonymous class or a nested class counts against the **top-level
class**, and anything in that nest touching `QitsHttpClients` satisfies it: the rule asks whether
the class decided, not whether one exact expression is wrapped, which bytecode cannot answer and a
reviewer can. qits-http-core's own package (`eu.wohlben.qits.http`) is exempt. A failure names the
call site and both repairs. A service that builds no client passes.

```java
@ArchTest static final ArchTests HTTP_CLIENTS = ArchTests.in(HttpClientRules.class);
```

Types matched **by name**, as everywhere here: no dependency on qits-http-core, and the fixture
mirror (`eu.wohlben.qits.http.QitsHttpClients`, `RawHttpClient`) in this module's test sources is
where a rename surfaces.

## IdRules

Guards qits-id-core's ids (qits-2910): new ids are UUIDv7, and a `UUID.randomUUID()` is a v4 id that
scatters B-tree inserts and carries no order. One rule, `newIdsAreVersionSeven`: no code unit may call
`UUID.randomUUID()` (or reference `UUID::randomUUID`) unless that method or constructor carries
`@RandomUuid(reason = …)` — the written opt-out for secrets, nonces and kept prefixes. The repair is
`Ids.newId()`.

Finer than `HttpClientRules` on purpose: the decision belongs to the **code unit**, not the class, so
one declared secret does not excuse the class's other ids. A lambda or method reference counts as
the method that holds it — ArchUnit reports a lambda body from its enclosing method — while a nested
or anonymous class inherits nothing, and a field initialiser cannot carry the annotation at all:
move the call into an annotated private method. qits-id-core's own package (`eu.wohlben.qits.id`) is
exempt. A failure names the call site and the repair. A service that mints no UUID passes.

```java
@ArchTest static final ArchTests IDS = ArchTests.in(IdRules.class);
```

Types matched **by name**: no dependency on qits-id-core, and the fixture mirror
(`eu.wohlben.qits.id.Ids`, `RandomUuid`) in this module's test sources is where a rename surfaces.

## DeskAdminParityRules

Guards the parity between `qits:admin-agent` and `qits:desk-admin` (qits-1621): the delivery desk
reaches every door the admin agent reaches, except the few a service lists as refused because the
door is the desk's own right or a ref write. Unlike the rules above, both factory methods take the
service's refusal list, so there is no bare `ArchTests.in(...)`:

```java
@AnalyzeClasses(packages = "eu.wohlben.qits.<service>.api",
    importOptions = ImportOption.DoNotIncludeTests.class)
class DeskAdminParityTest {
  private static final Set<String> REFUSED = Set.of("ProjectController.create", ...);

  @ArchTest
  static final ArchRule PARITY = DeskAdminParityRules.everyAdminAgentRouteAdmitsDeskAdmin(REFUSED);

  @ArchTest
  static final ArchRule REFUSALS = DeskAdminParityRules.refusedRoutesExistAndRefuse(REFUSED);
}
```

A **route** is a method annotated with one of jakarta.ws.rs' `GET`, `POST`, `PUT`, `PATCH`,
`DELETE`, `HEAD`, or one of WebSockets Next's `OnOpen`, `OnTextMessage`, `OnBinaryMessage`. Its
**effective roles** are its own `@jakarta.annotation.security.RolesAllowed` if it has one,
otherwise its declaring class's — a method-level `@RolesAllowed` fully replaces the class's rather
than adding to it, so an override to `qits:admin-agent` alone is judged on that override whatever
the class grants.

`everyAdminAgentRouteAdmitsDeskAdmin(refused)` fails every route whose effective roles admit
`qits:admin-agent`, is not named in `refused`, and does not also admit `qits:desk-admin`, with:
`<Class.method> admits qits:admin-agent but not qits:desk-admin (qits-1621); add the role or list
it as refused`. `refusedRoutesExistAndRefuse(refused)` is the other half: it fails every entry in
`refused` that names no route at all (a rename, a removal) or names a route that itself now admits
`qits:desk-admin` — a stale refusal — naming the entry and why.

Types matched **by name**, as everywhere here: this module carries neither a JAX-RS API nor
WebSockets Next, so a bare clone builds and the two frameworks' versions stay uncoupled from this
one's. The fixture mirror in this module's test sources, compiled against the real annotations, is
where a rename in either would surface.

## TestProfileBudgetRules

**At most one `QuarkusTestProfile` per module**, unless the duplicate implements
`NecessaryTestProfileDuplication`. Profiles live in test sources, so this rule gets its own test
class — one `@AnalyzeClasses` cannot both include and exclude tests:

```java
@AnalyzeClasses(packages = "eu.wohlben.qits.<service>",
    importOptions = ImportOption.OnlyIncludeTests.class)
class TestProfileBudgetTest {
  @ArchTest static final ArchTests PROFILES = ArchTests.in(TestProfileBudgetRules.class);
}
```

qits-workspaces-service's CI gate died four times on 2026-09-14 with `Process Exit Code: 137` — the
OOM killer — inside qits-ci's hard `QITS_CI_MEMORY_LIMIT=4g` step container: no failing test, no
stack trace, and a build that read as an infrastructure flake for as long as anybody kept rerunning
it. Measured cause: **each distinct `@TestProfile` is a Quarkus restart, and each restart retains its
application's classloader** — about 125 MB of metaspace never given back for the life of the fork.
Fourteen applications in one module's suite came to 1.71 GiB committed metaspace inside a 3.41 GiB
fork. `-XX:MaxMetaspaceSize` reclaims none of it; it only turns the SIGKILL into
`OutOfMemoryError: Metaspace`. The only lever is *fewer applications*, and profiles mint them.

**It counts profiles rather than comparing their configuration**, and that is the whole shape of the
rule. "No two profiles with equal config" would have caught none of the fourteen: almost every one
minted a *fresh temp directory* for a config key, which made its config map unequal to every other
**by construction** while buying nothing. Profiles that differ are the normal case even when the
duplication is pure accident, so difference cannot be the test. The count is — it is what the
metaspace is proportional to.

A failure names the offender *and every other unmarked profile in the module*, so one red build shows
the whole bill, prices the duplication, and gives the two repairs: merge it, or implement
`NecessaryTestProfileDuplication` and say in that class's javadoc why the two configurations cannot
be one. The marker's own javadoc carries the price list, so marking one is a purchase rather than a
silenced test; "it needs a different config map" is not a reason, since that was true of all fourteen.

Interfaces, abstract classes and anonymous classes are not counted: none can be named in a
`@TestProfile`, and a shared abstract base several profiles extend is the *repair* this rule asks
for. A module with no profile at all passes — the best state the rule describes, not a
misconfiguration.

`QuarkusTestProfile` is matched **by name**, the same trick as above, and it earns its keep twice
here: a compile dependency on `quarkus-junit5` would put the Quarkus test framework on every
consumer's classpath and pin the fleet's Quarkus version from an arch-rules release. The fixture
mirror in this module's test sources is where a Quarkus rename would surface.

## DatasourceBaselineRules

The datasource resilience baseline, as a build failure. Not an ArchUnit rule — it reads the service's
own MicroProfile config — but the same bargain, and a plain JUnit test:

```java
class DatasourceBaselineTest {
  @Test
  void everyPostgresDatasourceCarriesTheBaseline() {
    DatasourceBaselineRules.assertBaseline();
  }
}
```

It finds every datasource the service declares as `db-kind=postgresql` (named, default, or with a
quoted name) and demands all three lines on each:

```properties
quarkus.datasource.<name>.jdbc.driver=eu.wohlben.qits.db.PatientPgDriver
quarkus.datasource.<name>.jdbc.validate-on-borrow=true
quarkus.datasource.<name>.jdbc.acquisition-timeout=15S
```

A failure names the datasource, prints the exact line that is missing and what it costs to be
without it, and points at `docs/project-setup-quinoa-angular.md`. Every missing line is reported at
once. Datasources of another kind — h2 in a test — are left alone, and a URL over an unset
environment variable does not derail the scan.

**`acquisition-timeout` must be written down, not merely answerable.** It is the one line of the
three whose absence is invisible: Quarkus defaults it to `5S` — the very value the baseline replaces
— and reports that default like any other value, so a service that never wrote the line used to
pass. Measured on a live Quarkus 3.34.6 configuration, 2026-08-11: an unset `jdbc.max-size` answers
`50` and *appears among the property names*, from a source called `DefaultValuesConfigSource` at
ordinal `Integer.MIN_VALUE`. So neither the name nor the value decides it; where it came from does.
The rule now demands a declaration, from any source a person could have written, in the plain or the
profiled (`%prod.`) spelling. Every fleet service already writes `15S`, so this breaks nobody.

`assertBaseline(Config)` takes a configuration explicitly, for a test that wants to pin one shape.

The driver is named as a **string**, the same trick the ArchUnit rules use: this module depends on
neither qits-db-core nor a datasource, config carries names, and a bare clone builds with no platform
registry. The MicroProfile config API is a **provided** dependency — every Quarkus consumer already
has it on its test classpath.

## ProviderStateCoverageRules

Every provider state the golden masters record has its `@State` callback, as a build failure. A
provider's `golden-masters/index.json` lists every state a consumer can pin, and its pact verifier
carries one `@State("<name>")` method per state; nothing joined the two, so a recorded state without
its callback failed nowhere until a consumer pinned a pact naming it — and then the provider's gate
went red with `Provider state change callback failed`. A plain JUnit test:

```java
class ProviderStateCoverageTest {
  @Test
  void everyRecordedStateHasItsCallback() {
    ProviderStateCoverageRules.assertCovered(ConsumerPactVerificationTest.class);
  }
}
```

The index is found by walking up from the working directory, so a multi-module provider with
`golden-masters/` at its repository root needs nothing more. Both directions are checked and every
problem is reported at once: a recorded state no `@State` lists (naming the verifiers searched), and
a `@State` name the index does not record. Pass several verifiers — `ConsumerPactVerificationTest`
and `GatedConsumerPactVerificationTest` — and their callbacks count as one set; one `@State({"a",
"b"})` covers both names.

`assertCovered(Path goldenIndex, Set<String> unrecordedAliases, Class<?>... verifiers)` names the
index explicitly and declares callbacks kept on purpose for a name the index does not record. An
alias goes stale like anything else: one the index now records, or one no `@State` lists, fails too.

`@State` is matched **by name** and its `value()` invoked reflectively, so this module carries no
pact-jvm and the fleet's pact version stays its own; the fixture mirror of
`au.com.dius.pact.provider.junitsupport.State` in this module's test sources is where a pact-jvm
rename would surface. The index is parsed with Jackson, a **provided** dependency every Quarkus
consumer already has on its test classpath.

## EntityExposureRules and the entity map

Every `@Entity` is a **domain entity** by default and must reach at least one JAX-RS operation
through a DTO, unless qits-db-core's `@Technical` or `@Projection` marks it, or the service lists it
as a known gap with the ticket that will close it (qits-1945). One analysis,
`EntityExposure.analyze(JavaClasses) → ExposureMap`, feeds both the rules and a checked-in JSON map:

```java
@AnalyzeClasses(packages = "eu.wohlben.qits.<service>",
    importOptions = ImportOption.DoNotIncludeTests.class)
class EntityExposureTest {
  static final Set<String> KNOWN_GAPS = Set.of(); // "SimpleName qits-NNNN"

  @ArchTest
  static final ArchRule EXPOSED = EntityExposureRules.everyDomainEntityIsExposed(KNOWN_GAPS);

  @ArchTest
  static final ArchRule GAPS = EntityExposureRules.knownGapsAreReal(KNOWN_GAPS);

  @ArchTest
  static final ArchRule MARKERS = EntityExposureRules.markersAreWellFormed;

  @ArchTest
  static void map(JavaClasses classes) throws IOException {
    EntityExposure.verify(classes, "qits-<service>", KNOWN_GAPS, Path.of("../docs/entities.json"));
  }
}
```

The analysis links an entity to a type by **factory** (a static method or constructor on the type
reads the entity), **mapper** (a method with an entity parameter builds the type — a MapStruct
interface's abstract method is enough), **assembler** (a method reads the entity some other way,
Panache finders and `PanacheRepository<Foo>` calls included, and builds the type), **annotation**
(`@Exposes` on the type), or **via** one carrier type in between. A type reaches an operation when
the operation **returns** it (unwrapped through collections, `Optional`, `Uni`, `Multi`,
`CompletionStage`, `RestResponse`, qits-offline-core's `ChangesPage`, or held as a field of what is
returned), when a `Response`
operation's **body** news it, or when `@APIResponse(content = @Content(schema = @Schema(implementation
= …)))` names it (**schema**); an operation returning the entity itself exposes it **direct**ly.
The class javadoc of `EntityExposure` has the precise definitions.

Some types are never candidates, which changes the verdict as well as the map: an outbound REST
client — an interface annotated `@RegisterRestClient` — and every type nested in it (its request and
response records describe a call this service makes; its own `@GET`s are not this service's
operations either), and primary-key classes: whatever an entity's `@IdClass` names, and an
`@Embeddable` that is the type of an `@EmbeddedId` (other embeddables stay candidates). A key is
built from every row and read by every lookup, so as a carrier it would link anything to anything.
Nor is an enum class (`JavaClass.isEnum()`): a value like a status or a kind, never a carrier of
entity data, so it can be neither an entity→type link target, a via carrier, nor an operation row's
`dto` — only the enum class itself is excluded, never a type merely nested in one. Nor are classes
from test output — test-classes directories and `-tests.jar` test-jars — never take part, whatever
import options the caller passes: `mvn verify`/`package` puts a sibling module's `-tests.jar` (its
`<artifact>-<version>-tests.jar`, consumed by this module's own tests) on the classpath alongside
its `target/classes`, where `mvn test` only sees `target/classes`; `ImportOption.DoNotIncludeTests`
recognizes its own build's `test-classes` layout but not a dependency's test-jar, so without this
exclusion a service's map and gate would differ between `test` and `verify` (qits-1945).

Two known limits, both lenient: a **body** link counts anything an operation's body builds or gets
back from a call, an authentication lookup included; and only JAX-RS doors are seen, so an entity
handed out only on a Vert.x `Router` route or another non-JAX-RS door reads as unexposed.

`everyDomainEntityIsExposed` fails an unmarked, unexposed, unlisted entity and names the three ways
out. `knownGapsAreReal` fails a malformed entry and one that names no entity, a marked one, or one
an operation now exposes. `markersAreWellFormed` fails a blank `@Technical` reason, a `@Projection.of`
not shaped `<application>:<EntitySimpleName>`, both markers at once, either on a non-entity, and
`@Exposes` on an entity. `EntityExposureRules.all(gaps)` folds the three into one rule.

`EntityExposure.verify` renders the map — `formatVersion`, `application`, and per entity its table,
marking, known gap, linked `dtos` (type, kind, via, site) and `operations` (operationId, method,
path, dto, kind, cardinality), all sorted, LF, trailing newline — and compares it with the file; a missing or
different file fails with a diff. The map is **pruned** to stay reviewable as a diff: the verdict is
taken over every link, but `dtos` lists only the types on a path to an operation, **one link per
type** — the most direct, `direct > annotation > factory > mapper > assembler > via`, ties broken by
`site` — plus a `via` link's carrier; links to types no operation hands out are dropped, so an
unexposed entity records `dtos: []`. `operations` holds **one row per (operationId, method, path)**:
where several of the entity's DTOs reach the same operation, `dto` is the best one by kind,
`direct > returns > schema > body`, ties broken by `dto` FQN lexicographically, and `kind` is that
row's kind. `cardinality` says whether the answer carries several of the entity's data
(`collection`: a `List`, array, `Multi`, map values, a page of its rows, a `ChangesPage<T>`, a
`@Schema(type = ARRAY)`)
or one (`single`), decided over every type of the entity's reaching the row less the transparent
ones — pure wrappers whose fields hold imported types beside at most primitives, boxed numbers and
booleans (`Page(List<Row> rows, int total)`), looked through at no depth cost — then less, in turn,
any `via`-linked type where another kind is left (`via` is the weakest evidence: a type reached
only through a carrier) — the shallowest field depth first, then the most direct link kind (format
version 2); a wrapper carrying a `String` such as a cursor is not transparent — except
qits-offline-core's `eu.wohlben.qits.offline.ChangesPage`, known by name and unwrapped to its type
argument like a `List`, so a changed-since read maps as `collection` despite its `nextCursor`. A row
whose operation, or the operation's class, carries `@OfflineCapable` also records `"offline": true`
after its `cardinality`; every other row has **no** `offline` key at all, so a map without offline
operations renders the same bytes it did before the key existed and the format version stays 2
(qits-2148). `-Dgolden.update=true` (or
`QITS_GOLDEN_UPDATE=true`) writes it instead. Every judged type is matched **by name**; the fixture mirror of the three markers and the
real JAX-RS, JPA and MicroProfile OpenAPI annotations in this module's test sources are where a
rename surfaces, and `EntityExposureUsageTest` runs the snippet above against a checked-in map.

## OfflineCapableRules

Holds a service's offline operations — qits-offline-core's `@OfflineCapable` on a JAX-RS `@GET`,
`@POST`, `@PUT`, `@PATCH` or `@DELETE` method, or on its class — to the conventions an offline
client relies on (qits-2148). An operation's answer is its return type looked through `Uni`,
`RestResponse`, `CompletionStage` and `Optional`, as the entity map's cardinality looks through them:

- `updatesTakeIfMatch()`: a `PUT`, `PATCH` or `DELETE` takes an `@HeaderParam("If-Match")`
  parameter, for `RecordVersions.require`. A `POST` create needs none; `Idempotency-Key` covers it.
- `collectionReadsTakeSince()`: a `GET` never answers a collection, array, map or `Multi`; it answers
  `ChangesPage<T>`, and then takes `@QueryParam("since")`.
- `readsAnswerOfflineRecords()`: what a `GET` answers, or `ChangesPage`'s type argument, implements
  `OfflineRecord`.
- `operationsCarryOfflineMark()`: the method carries `@Extension(name = "x-qits-offline", value =
  "true")`, directly or inside `@Extensions` — MicroProfile OpenAPI does not read
  `@OfflineCapable`, and the exported OpenAPI is where the PWA lint rules look.

A `GET` answering a raw `Response` names no type in its bytecode, so the two read rules let it pass.
Every rule allows an empty selection, so a service with no offline operation passes, and each
message names the method as `Owner.method(ParamSimpleNames)`:

```java
@AnalyzeClasses(packages = "eu.wohlben.qits.<service>",
    importOptions = ImportOption.DoNotIncludeTests.class)
class OfflineCapableTest {
  @ArchTest static final ArchRule IF_MATCH = OfflineCapableRules.updatesTakeIfMatch();
  @ArchTest static final ArchRule SINCE = OfflineCapableRules.collectionReadsTakeSince();
  @ArchTest static final ArchRule RECORDS = OfflineCapableRules.readsAnswerOfflineRecords();
  @ArchTest static final ArchRule MARK = OfflineCapableRules.operationsCarryOfflineMark();
}
```

`OfflineCapableRules.all()` folds the four into one rule. qits-offline-core's types are matched **by
name**, so this module does not depend on it; the fixture mirror of `OfflineCapable`,
`OfflineRecord`, `ChangesPage` and `Tombstone` in this module's test sources is where a rename
surfaces.

## The call chain: origin trace and on-behalf-of

Every hop of one request chain — calls 1 → 2 → 3, and the events they cause — sees the same two
values (qits-2542, feature qits-2692). qits-toggles freezes an evaluation on the first, and matches
its user rule on the second.

| Header | `ChainContext` | Span attribute | |
| --- | --- | --- | --- |
| `X-Qits-Origin-Trace-Id` | `originTraceId()` | `qits.origin_trace_id` | The 32-lowercase-hex W3C trace id of the chain's **first** call. Always present in a scope. |
| `X-Qits-On-Behalf-Of` | `onBehalfOf()` | `qits.on_behalf_of` | The bearer `sub` of the person (user UUID) or agent (`tok-…`) the chain acts for; `null` when nobody — a scheduler's chain, an anonymous one. |

**The API** is `ChainContext`, here in qits-http-core:

- `ChainContext.current()` is the chain this thread works for, `null` outside any.
- `ChainContext.with(chain, runnable)` / `call(chain, callable)` run a body inside a chain and
  restore what was there — for the event dispatcher and for any hand-off to an executor, which
  captures `current()` first. It is a plain `ThreadLocal`, deliberately not inheritable: the
  discipline of qits-eventstream's `CausationScope`.
- `ChainContext.outgoing()` is what an outgoing call carries: `current()`, or outside any scope (a
  scheduler, a startup hook) a chain starting at the current span's trace id on behalf of nobody.
- `parseOrigin` / `parseOnBehalfOf` are the validation both sides share.

**Outbound, nothing to write.** `ChainClientFilter` stamps both headers on every REST-client
request and `TracingHttpClient` on every raw `QitsHttpClients` request (a WebSocket handshake
too; an async send captures the chain before its retries leave the caller's thread). A header the
caller set itself wins; there are no hand-stamped call sites.

**Inbound, in qits-auth-core**, where the validated bearer is at hand — `ChainServerFilter` for
JAX-RS, `ChainRouteRecorder` for plain Vert.x routes; both apply `ChainRule`:

- **A plain service client** — a JWT whose `groups` contain `qits:system`, with no
  `context_kind`, no `credential_type`, no `act` and a `sub` that is not a commissioned `dyn-`
  client — has both headers **inherited** when well-formed. Without the origin header the request's
  own SERVER-span trace id starts the chain; without the on-behalf-of header there is nobody.
- **Any other authenticated caller** — a person, an agent, a desk, a `dyn-` client, an exchanged
  token — has both headers **ignored**: the chain starts at its own trace id and acts on behalf of
  its own `sub`. A person's or an agent's call always speaks for its own bearer.
- **Anonymous**: its own trace id, nobody.
- **Malformed values are ignored, never echoed onward**: an origin that is not 32 lowercase hex
  (or is all zeros), an on-behalf-of that is blank, longer than 255 characters, padded with
  whitespace or carrying a control character. Without OpenTelemetry a random trace id stands in
  for the request's own, so a scope always has an origin.

This is the anti-impersonation rule's **second wall**. The first is qits-edge-service, which strips
every `X-Qits-*` header from all callers but a `qits:system` bearer, and keeps these two for that
one (`SERVICE_ATTRIBUTION`, qits-2693). A browser cannot put either header past the edge.

`ChainServerFilter` swaps the scope in on the resource method's thread and its response half
restores it, as `EnvironmentServerFilter` does. `ChainRouteRecorder` is one `router.route()` at order
-120 — **after** Quarkus authenticates (-200) and before it authorizes (-100), because the rule needs
the identity; under lazy authentication it resolves the deferred identity only for a JWT-shaped
`Authorization: Bearer` that comes with a chain header, and leaves any other request anonymous
without touching it, since resolving would make lazy authentication proactive and a failed
resolution ends the request in Quarkus' empty 401 (qits-2748). It keeps the chain on the routing context (`ChainRouteRecorder.of(rc)`) and runs the rest
of routing inside it, so a synchronous handler reads `ChainContext.current()`; a handler that moves
to a worker re-establishes `of(rc)` with `with`. Neither ever fails a request.

---

# qits-auth-core

## What it is

**A service authenticates only bearers.** Every caller — a person's browser page
or another service — arrives with a bearer token from qits-idp, and the service
validates it with its own `quarkus-oidc`; this jar reads the result. No identity
is read from a header: there is no forward-auth mechanism and no `X-Qits-User` /
`X-Qits-Roles` (it was removed in qits-1338, epic qits-543; the edge stopped
writing those headers in qits-1373). A request with no bearer is anonymous.

`MachineAuth` answers "does this caller hold a token for me, covering this
project / workspace / branch", behind a rollout gate so a service can ship the
check before qits-idp exists.

**It stays thin on purpose.** No `quarkus-oidc` dependency — validation is the
service's own choice of extension and config. This jar carries the vocabulary,
the claim checks and the gate.

### Public surface

| Class | |
| --- | --- |
| `QitsClaims` | The claim names (`project`, `workspace`, `branch`), the never-granted `act` of an exchanged token, and the `*` that covers every value. Service ids are config, never constants. |
| `MachineIdentity` | Static, CDI-free reads of a validated token off a `SecurityIdentity`; `actor(JsonWebToken)` names the client an exchanged token was minted for (its `act.sub`). |
| `MachineAuth` | The `require*` guards, and the rollout gate they sit behind. |
| `ChainRule`, `ChainServerFilter`, `ChainRouteRecorder` | The inbound half of the call chain: which `ChainContext` (qits-http-core) a request runs in, honouring `X-Qits-Origin-Trace-Id` / `X-Qits-On-Behalf-Of` only from a plain service client. See [the call chain](#the-call-chain-origin-trace-and-on-behalf-of). qits-auth-core depends on qits-http-core for it. |
| `WorkloadPrincipal` | The workload principal grammar (`application:` / `agent:` / `project:` / `subject:`) shared by qits-egress's grants and the workload certificates. See [workload principals](#workload-principals). |

## Adoption

The same shape qits-ci-service uses for
`components/qits-eventstream/qits-eventstream-javalib`: a nested submodule the
consuming reactor builds in place. The submodule takes the repository's name;
the checkout directory keeps the short one, because it is also the reactor
module path. From the consuming service's repo root:

```sh
git submodule add --name qits-integrations-quarkus-javalib \
  https://github.com/QuicklyIterateTheSoftware/qits-integrations-quarkus-javalib.git \
  qits-integrations-quarkus
git config -f .gitmodules submodule.qits-integrations-quarkus-javalib.ignore all
git config -f .gitmodules submodule.qits-integrations-quarkus-javalib.update merge
git submodule set-branch --branch main qits-integrations-quarkus
```

`--name` is not optional — see the superproject's CLAUDE.md for why.

Then add the directory to the reactor, ahead of the module that uses it:

```xml
<modules>
    <module>qits-integrations-quarkus</module>
    ...
    <module>service</module>
</modules>
```

The directory is this repo's aggregator pom, so Maven picks up `qits-auth-core`
— and anything added here later — on its own. Manage the version in the
service's parent, beside the other reactor modules:

```xml
<dependency>
    <groupId>${project.groupId}</groupId>
    <artifactId>qits-auth-core</artifactId>
    <version>${project.version}</version>
</dependency>
```

…then depend on it version-less from the `service` module.

Finally, in the service:

1. **Do not** copy this jar's `qits.auth.machine.*` keys into the service's own
   `META-INF/microprofile-config.properties`. This jar ships them at the same
   ordinal (100), and two files carrying one key make the winner arbitrary.
   A leftover `qits.auth.forward.*` key is dead: nothing reads it any more.
2. A fresh clone now needs `git submodule update --init` before `./mvnw verify`.
   An uninitialised submodule fails as maven's `Child module … does not exist`,
   before a line compiles.

## Config

| Key | Default | Meaning |
| --- | --- | --- |
| `qits.auth.machine.required` | `false` | The rollout gate. |
| `qits.auth.machine.platform-audience` | `qits-platform` | The one audience every token on the platform carries (rulings 2026-09-13). An enforced call demands it and accepts nothing else. Blank names no audience a token could carry, so it refuses every enforced call. |

Defaults ship in this jar's `META-INF/microprofile-config.properties`
(ordinal 100), below the service's `application.properties` (250) and env (300).

### Bearer validation and token fetching

The service adds these itself:

```xml
<dependency>
    <groupId>io.quarkus</groupId>
    <artifactId>quarkus-oidc</artifactId>
</dependency>
<dependency>
    <!-- only if the service also CALLS another service -->
    <groupId>io.quarkus</groupId>
    <artifactId>quarkus-oidc-client</artifactId>
</dependency>
```

Validating inbound bearers — the same block in every service, because the
audience is the same in every service:

```properties
quarkus.oidc.auth-server-url=http://qits-idp:8080/idp
quarkus.oidc.application-type=service
# Discovery off: the fetch is internal on qits-net while the issuer string is a
# public URL, so the JWKS path is given rather than looked up. It is joined onto
# auth-server-url, so it is `jwks`, not `/idp/jwks`.
quarkus.oidc.discovery-enabled=false
quarkus.oidc.jwks-path=jwks
quarkus.oidc.token.audience=qits-platform
```

Set `quarkus.oidc.token.issuer` when the two diverge — they do the day the idp
serves users at a public URL and the services keep fetching direct.

Bearer validation is the only authentication a service does: a request with no
`Authorization` header is anonymous, and nothing in this jar turns a header into
an identity. A dev or test run that needs a caller presents a token (or uses
`@TestSecurity`) — there is no synthetic dev user any more.

Fetching outbound tokens (qits-ci calling qits-cd):

```properties
quarkus.oidc-client.auth-server-url=http://qits-idp:8080/idp
quarkus.oidc-client.discovery-enabled=false
quarkus.oidc-client.token-path=token
quarkus.oidc-client.client-id=qits-ci
quarkus.oidc-client.credentials.secret=${QITS_CI_CLIENT_SECRET}
quarkus.oidc-client.grant.type=client
quarkus.oidc-client.grant-options.client.audience=qits-platform
```

`quarkus-oidc-client` caches and refreshes, so an idp restart pauses new-token
issuance and nothing else — validation runs off cached JWKS.

## Enforcing

Inject `MachineAuth` and call one `require*` method where the decision belongs.
It works the same from a JAX-RS filter and from a resource method.

```java
@Inject MachineAuth machineAuth;

@POST
@Path("/post-receive")
public Response postReceive(@Valid PostReceiveEvent event) {
  machineAuth.requireProject(event.repoId());
  ...
}
```

| Call | Demands |
| --- | --- |
| `require()` | A machine token carrying the platform audience. |
| `requireProject(p)` | …and a `project` claim equal to `p`. |
| `requireWorkspace(w)` | …and a `workspace` claim equal to `w`. |
| `requireBranch(b)` | …and a `branch` claim equal to `b`. |
| `requireClaim(name, v)` | …and any claim named in `QitsClaims`. |
| `permits(name, v)` | The same decision as a boolean, for filtering a list. |
| `enforced()` | Whether the gate is on. Log the posture with it; do not branch on it. |

An absent claim is a mismatch: a token never granted a `project` may not act on
one.

An enforced call demands the platform audience: `aud` names
`qits.auth.machine.platform-audience` (`qits-platform`) or the call is refused.
There is one audience for every token on the platform (rulings 2026-09-13) — the
audience says the token was minted for this platform, and a role or a claim,
never an audience, decides what the caller may then do.

A blank `qits.auth.machine.platform-audience` refuses every enforced call. It is
the only audience there is, so blanking it names nothing a token could carry; it
is a misconfiguration, not a way to switch the audience check off.

### The wildcard

A claim value of `*` (`QitsClaims.ANY`) covers every value. A client granted
`project=*` passes `requireProject(anything)`.

That is how a service acting across all of something holds its claim rather than
being granted a list that grows: qits-githost holds every project's
repositories, so its token says `project=*`.

The wildcard is read on the token side only. Passing `"*"` as the *target* asks
about a thing named `*` and gets the ordinary equality answer, so no call site
can widen its own check with it. And a wildcard on one claim grants nothing on
another — `project=*` still fails `requireWorkspace(...)`.

A failure throws `UnauthorizedException` (401) when no machine token was
presented, `ForbiddenException` (403) when one was but it does not cover the
target. Quarkus REST maps both — no exception mapper needed.

Reach for `MachineIdentity`'s static methods when the decision is more than an
equality check; they take the identity explicitly and need no CDI.

Spell claim names from `QitsClaims` (`PROJECT`, `WORKSPACE`, `BRANCH`, `ANY`). A
mistyped claim name reads as "claim absent", which is a silent pass on an
unenforced path.

**Service ids are not in `QitsClaims`, and none may go back in.** Every service
is deployed once per environment as `<env>-qits-<app>`, so an id is deployment
knowledge: a service reads its own id and its peers' from injected config — it is
never an `aud` value, which is always `qits-platform`. `CI`, `CD`, `ARTIFACTS`,
`WORKSPACES` and `GATEWAY`
were constants here and are gone with the last of the platform-scoped services.

### The gate

`qits.auth.machine.required` is `false` everywhere until qits-idp is deployed.
Off, every `require*` returns at once and the endpoint behaves exactly as it
does today — network trust, no bearer needed. That is what lets enforcement code
ship first and switch on later, one service at a time, with an env var.

There is no third state, and nothing else to configure: turning the gate on needs
no second key, because the audience it enforces is `qits-platform` in every
service.

### Phase-1 call sites

| Service | Endpoint | Call |
| --- | --- | --- |
| qits-ci | `POST /ci/api/events/*` | `requireProject(<the event's project>)` — replaces `CiTokenFilter` / `X-CI-Token`. |
| qits-cd | `POST /cd/api/events/build-succeeded` | `require()`. |
| qits-artifacts | JAX-RS writes under `repositories`, `store`, `gc`, `mirror-upstreams` | `require()` — replaces `ArtifactsTokenFilter` / `X-Artifacts-Token`. `/artifacts/git/*` and `/v2/*` are unchanged. |

Every token carries `qits-platform`, so `require()` means "a token minted for
this platform"; what the caller may do with it is the claim's business.


## Workload principals

`WorkloadPrincipal` (epic qits-2626, qits-2755) is the one copy of the principal
grammar. qits-certificates issues certificates with it, and qits-egress accepts
them and keys its grants with it, so the two cannot disagree.

- **`fromClaims(claims, environment)` / `fromToken(jwt, environment)`** map a
  validated token. A service's own client token (`sub` is `<env>-<application>`,
  `groups` holds `clients/<sub>` and `qits:system`) is `application:<application>`.
  Otherwise the token is `agent:<agent>`, keeping its `project`; then
  `project:<project>`; then `subject:<sub>`. This is the mapping qits-egress had
  in `identity/Principal.of`, unchanged.
- **`issuanceRefusal(claims, environment)`** is null when the token may have a
  workload certificate. It names the reason otherwise: an exchanged token (`act`),
  a person's token (`credential_type`), a `subject:` principal, or a name that
  could read two ways. A name must match `[A-Za-z0-9][A-Za-z0-9._-]{0,127}`, so
  `project:*` is refused.
- **`uris()`** returns the URI subjectAltNames a certificate carries:
  `urn:qits:principal:<kind>:<name>`, plus `urn:qits:project:<project>` for an
  agent.
- **`fromCertificate(x509)`** reads a client certificate back. It needs EKU
  clientAuth, exactly one `urn:qits:principal:` URI of a known kind with a fit
  name, and at most one `urn:qits:project:` URI. Anything else gives null. The
  subject CN is never read. Chain and validity are the TLS layer's to check.

---

# qits-environment-core

## What it is

The environment tier as an ambient value. The platform has environments (`dev`, `prod`) and one
platform plane serving all of them; qits-deployments injects `QITS_ENVIRONMENT=<name>` into every
environment-tier service and deliberately nothing into a platform-tier one. This module makes that
fact travel:

- **`EnvironmentClientFilter`** stamps `X-Qits-Environment` on every outgoing REST-client request:
  `qits.environment` (the MicroProfile reading of `QITS_ENVIRONMENT`), or the literal `platform`
  where a deployment injects none — a process the deployer gives no tier is, by the platform's own
  definition, serving every tier. A header the caller set itself wins.
- **`EnvironmentServerFilter`** reads the header on the way in and holds it in
  **`CallerEnvironment`** for the resource method, so a platform service learns which tier is
  calling without reading headers itself. Absent or blank is `null` — an unstamped caller is
  *unknown*, never assumed `platform`, because an absence of a claim is not a claim.
- **`EnvironmentHeader`** is the constants: `NAME`, `PROPERTY`, `PLATFORM`.

Both filters are `@Provider`-discovered through the jandex index: a consumer registers nothing, and
a consumer without `quarkus-rest`/`quarkus-rest-client` never instantiates them. The pom carries
the JAX-RS, annotation and MP-config **API jars only** — never `quarkus-rest`, which would bolt an
HTTP server onto every consumer.

```xml
<dependency>
    <groupId>eu.wohlben.qits</groupId>
    <artifactId>qits-environment-core</artifactId>
</dependency>
```

The header is inside the edge's reserved `X-Qits-*` namespace on purpose: qits-platform-edge strips
every client-supplied `X-Qits-*` header at the outer door, so an outside caller cannot claim a
tier. A caller building requests by hand (`java.net.http.HttpClient`) stamps the same header itself
— the snippet is in `EnvironmentHeader`'s javadoc.

**The same property is stamped onto every published event** by
`components/qits-eventstream/qits-eventstream-javalib`
(`EventEnvelope.environment`, same `platform` fallback), whose extraction rule forbids importing
`EnvironmentHeader` — the string `qits.environment` is deliberately spelled in both repositories,
so grep both on a rename. `CallerEnvironment` follows `CausationScope`'s thread discipline whole:
restore-not-clear, `remove()` for null, a plain `ThreadLocal` that does not follow work — capture
`current()` before handing work to an executor and re-establish it with `with(...)`.

---

# qits-http-core

## What it is

Most of the platform calls its neighbours with a raw `java.net.http.HttpClient`, and Quarkus'
OpenTelemetry instruments only the REST client. A raw request leaves with no `traceparent` and
nothing naming the caller, so the receiver opens a parentless SERVER span — 5077 of them in three
hours, measured live — and the trace cannot say whose request it was. This module closes both gaps:

- **`QitsHttpClients`** is an `@ApplicationScoped` bean whose `wrap(HttpClient)` returns a
  **`TracingHttpClient`**: per request, a CLIENT span (named for the method; `http.request.method`,
  `url.full` without query or userinfo, `server.address`, `server.port`,
  `http.response.status_code`; an error on an exception or a 5xx), that span's W3C trace context in
  the headers, and `X-Qits-Caller` unless the request already carries one. Pool, executor, TLS and
  lifecycle stay the wrapped client's; a WebSocket handshake is stamped too. With the OpenTelemetry
  SDK disabled or absent it falls back to a no-op and still stamps the caller.
- **`CallerClientFilter`** stamps `X-Qits-Caller` on every REST-client request — Quarkus already
  sends the trace context there, but not the caller. A header the caller set itself wins.
- **`CallerServerFilter`** records an inbound `X-Qits-Caller` on the current (server) span as
  `qits.caller`: trimmed, capped at 128 characters, nothing for absent or blank.
- **`CallerRouteRecorder`** does the same for every request on the Quarkus HTTP router, plain
  Vert.x routes included — qits-githost's git and blob routes and qits-artifacts' registries are
  `@Observes Router` handlers no JAX-RS filter ever sees. It is an `@Observes Router` bean itself,
  one `router.route()` at order -10 000 (ahead of every application route, behind only Quarkus'
  `Integer.MIN_VALUE` plumbing) that records and always calls `next()`. It reads the SERVER span
  off the request's own Vert.x context, where Quarkus' OpenTelemetry attached it, falling back to
  `Span.current()`. A consumer without an HTTP server has no `Router` and never registers it.
- **`CallerHeader`** is the constants and the value: `quarkus.otel.service.name`, falling back to
  `quarkus.application.name` — the caller's deployed identity, identical to its spans'
  `service.name`. A process with neither stamps nothing.
- **`RetryPolicy`** rides out an edge switchover — see [Retry](#retry) below. Every client
  `QitsHttpClients.wrap` builds applies it, and **`RetryClientFilter`** applies its status half to
  every REST client.
- **`@RawHttpClient(reason = …)`** is the written opt-out for a class that must keep an unwrapped
  client — calls to external hosts, which have no business receiving the platform's trace ids, and
  transports such as an OTLP exporter that must not trace themselves.

The header sits in the edge's reserved `X-Qits-*` namespace, so qits-platform-edge strips any
client-supplied copy. **It is diagnostic, not authentication**: nothing may authorize on it, and
the validated bearer stays the principal.

API jars (JAX-RS, annotation, MP-config, OpenTelemetry API, jboss-logging; CDI API provided), the
filters and the bean discovered through the jandex index, plus one extension: `quarkus-vertx-http`,
compile scope as in qits-auth-core. ArC registers CallerRouteRecorder's Router observer in every consumer, so a module
without an HTTP server of its own fails to boot when the Router class is missing.

## Adoption

```xml
<dependency>
    <groupId>eu.wohlben.qits</groupId>
    <artifactId>qits-http-core</artifactId>
</dependency>
```

```java
@Inject QitsHttpClients clients;

HttpClient client = clients.wrap(HttpClient.newBuilder()
    .connectTimeout(Duration.ofSeconds(5))
    .build());
```

Build the client once and keep it, as before. A class that must keep a raw client for an external
host says so where a reviewer reads it:

```java
@RawHttpClient(reason = "calls api.github.com; no platform headers leave the estate")
class GithubClient { … }
```

`QitsHttpClients.wrap(raw, openTelemetry, caller)` is the same wrapper without CDI. qits-arch-rules'
`HttpClientRules` holds a service to all of this — see there.

## Retry

Services call each other through the public edge. The edge updates start-first, but the routing
mesh can drop a connection when the old task stops, and a not-yet-ready edge answers `503` with
`Retry-After: 1`. `RetryPolicy` is the one answer to both: patience for a switchover, a clear
failure for anything longer.

| | Retried for | |
| --- | --- | --- |
| Connection refused, connect timeout, TLS handshake failure | **every method** | Nothing reached the peer, so a second attempt cannot be a second effect. |
| Reset, broken pipe, EOF before a response | `GET` `HEAD` `PUT` `DELETE` | The request may have arrived; only an idempotent method survives a resend. |
| `502`, `503`, `504` **with** `Retry-After` | `GET` `HEAD` `PUT` `DELETE` | The header is what makes it a switchover. `POST` and `PATCH` are never resent once a response arrived. |
| Unresolvable host, request timeout, any other status, a `503` without `Retry-After` | never | A DNS failure is a wrong name, not a rollover; a bare `503` is an application's answer. |
| Any request to a **loopback target** — `localhost`, `*.localhost`, `127.0.0.0/8`, `::1` | never (by default) | A service reaches its own host at `http://localhost:8080`, never through the edge, so there is no switchover to wait out; a refusal there is a process that is not listening. |

**Timing.** 250 ms, doubling, within **30 s** from the first attempt. A `Retry-After` in seconds
raises a pause to at least that long; one that points past the remaining budget ends the retries at
once. A pause is cut to the budget left, no attempt starts after it, and then the **last error is
raised, or the last response returned**, unchanged. `qits.http.retry.budget` (`PT10S`, `10s`,
`500ms`, `0` for off) overrides the budget for the CDI bean and the filter;
`QitsHttpClients.of(otel, caller, policy)` and `wrap(raw, otel, caller, policy)` take one
explicitly. The loopback exemption is read off the URI as written — no name is resolved — and it is
what keeps a consumer test that points a client at `127.0.0.1:1` or a closed local port as fast as
it was. `RetryPolicy.standard().withLoopbackRetries()` opts back in, for a test that stands a local
server in for the edge (this module's own do). The clock and the pauses are `RetryPolicy.Timing`,
so tests run the budget in virtual time.

**Never retried at all**: a body that cannot be sent twice (for `java.net.http`, anything but the
JDK's empty, byte-array, string and file publishers; for the REST client, streams, readers,
publishers, multipart) and any request that opens an event stream — SSE reconnection belongs to
its subscriber.

**Logging.** One WARN per call that needed a second attempt, when it is over — `GET
qits-ci.qits.example got through after 3 attempts in 1250 ms (retry budget 30000 ms): HTTP 200`, or
`gave up` with the last status or exception. Each attempt is DEBUG. In the trace every attempt is its
own CLIENT span, a resend carrying `http.request.resend_count`.

**The REST client gets the status half only.** `RetryClientFilter` is a `@Provider`
`ClientResponseFilter`, registered the way `CallerClientFilter` is, so every REST client in a
consuming service picks it up with no per-client code. On a switchover answer it sends the same
request again through the same configured client (its TLS, timeouts and providers) and puts the
final status, headers and body where the caller reads the first. It does **not** retry a REST
client's connection failure: the Quarkus REST client has no public retry hook, and a filter cannot
recover an exchange whose transport failed — the throwable is already recorded in the client's
internal request context. MicroProfile Fault Tolerance `@Retry` is per interface, and rewriting every
interface would take an extension, which this module is not. A REST call that must survive a refused
connection wraps itself in `RetryPolicy.execute(…)`, or moves to a wrapped `HttpClient`. The filter
also stands aside when response filters run on an I/O thread, where waiting would block the event
loop; under Quarkus they run on a worker.

---

# qits-offline-core

## What it is

The server half of offline-first PWAs (qits-2148). A client that queues writes while offline and
replays them later needs three promises from the server, and until now no service made any of them:
a replayed write is applied once, a write against a record that changed meanwhile is refused rather
than applied (the server is authoritative; never last-write-wins), and a collection can be read as
"what changed since my cursor", deletions included. Every refusal answers one shape,
`application/problem+json`, so the client can tell "conflict, and here is the server's record"
apart from everything else.

All of it is **opt-in per operation**: `@OfflineCapable` on a JAX-RS resource class (all its
operations) or on single operations. A resource without it behaves as before the jar arrived.

| Piece | What it does |
| --- | --- |
| `@OfflineCapable` | `@InterceptorBinding`, `RUNTIME`, `TYPE` and `METHOD`. Switches on everything below. |
| `IdempotencyInterceptor` | `POST`/`PUT`/`PATCH`/`DELETE` with `Idempotency-Key`: runs once per (caller, key), replays the first 2xx answer with `Idempotency-Replayed: true`. |
| `OfflineRecord` | `Object id()`, `long version()`: the DTOs offline operations answer. |
| `ETagFilter` | An offline `GET` answering 200 with an `OfflineRecord` gets `ETag: "<version>"`. |
| `RecordVersions.require(ifMatch, currentVersion, current)` | The resource's check inside its write transaction: 428 without a version, 412 with `current` on a stale one. |
| `Changes`, `ChangesPage`, `Tombstone`, `Tombstones`, `ChangeCursor` | Changed-since reads by transaction id, deletions as tombstones. |
| `Problems`, the exceptions and their mappers | The problem types below, answered as `application/problem+json`. |
| `OfflineSchemaCheck` | Fails boot, naming what is missing, when an `@OfflineCapable` bean exists and the schema does not. |

## Problems

`{type, title, status, detail}`, plus `current` (the record) and `currentVersion` where relevant.
The `type` URNs are constants in `Problems`; a client switches on them, so never reword one.

| type | status | when |
| --- | --- | --- |
| `urn:qits:problem:stale-version` | 412 | `If-Match` names an older version. `current` is the record now, and `ETag` its version. |
| `urn:qits:problem:version-required` | 428 | update/delete without `If-Match`, with `*`, a weak or a malformed one |
| `urn:qits:problem:idempotency-key-reused` | 422 | same key, same caller, different request |
| `urn:qits:problem:idempotency-key-invalid` | 400 | the key is not 1-255 printable ASCII characters |
| `urn:qits:problem:cursor-expired` | 410 | `since` is older than tombstone retention; the client re-syncs from scratch |
| `urn:qits:problem:cursor-invalid` | 400 | `since` does not decode |

A resource throws `StaleVersionException(current, currentVersion)`, `VersionRequiredException`,
`CursorExpiredException` or `CursorInvalidException` (all `OfflineProblemException`s), and
`OfflineProblemMapper` writes them. JPA's `jakarta.persistence.OptimisticLockException` — a race
between the check and the commit — is mapped to `stale-version` without `current`; the client
re-reads. The body is serialized with the service's CDI `ObjectMapper` and written as a string, so no
JSON provider has to accept the `problem+json` media type.

## Adoption

```xml
<dependency>
    <groupId>eu.wohlben.qits</groupId>
    <artifactId>qits-offline-core</artifactId>
</dependency>
```

The service already holds what it needs: quarkus-rest-jackson, quarkus-agroal with
quarkus-jdbc-postgresql, quarkus-narayana-jta. Then copy
`META-INF/qits-offline/schema.sql` (below) into a Flyway migration of its own — its own V-number,
its entity diagram regenerated — and write the resource:

```java
@Path("/things")
@OfflineCapable
public class ThingResource {

  @Inject Changes changes;
  @Inject Tombstones tombstones;

  @POST                                       // no If-Match: Idempotency-Key covers a create
  @Extension(name = "x-qits-offline", value = "true")
  public Response create(ThingInput in) { … tombstones.clear("things", id); … }

  @PUT @Path("{id}") @Transactional
  @Extension(name = "x-qits-offline", value = "true")
  public Thing update(@PathParam("id") String id, @HeaderParam("If-Match") String ifMatch, ThingInput in) {
    Thing current = load(id);
    RecordVersions.require(ifMatch, current.version(), () -> current);
    …
  }

  @DELETE @Path("{id}") @Transactional
  @Extension(name = "x-qits-offline", value = "true")
  public void delete(@PathParam("id") String id, @HeaderParam("If-Match") String ifMatch) {
    Thing current = load(id);
    RecordVersions.require(ifMatch, current.version(), () -> current);
    …
    tombstones.record("things", id, current.version());
  }

  @GET @Path("{id}")                          // ETagFilter adds ETag: "<version>"
  @Extension(name = "x-qits-offline", value = "true")
  public Thing get(@PathParam("id") String id) { … }

  @GET
  @Extension(name = "x-qits-offline", value = "true")
  public ChangesPage<Thing> list(@QueryParam("since") String since) {
    return changes.page("things", "things", "id", since,
        row -> new Thing(row.getString("id"), row.getString("name"), row.getLong("version")));
  }
}
```

**OpenAPI.** Every offline operation also carries `@Extension(name = "x-qits-offline", value =
"true")` (MicroProfile OpenAPI) itself: MP OpenAPI does not read meta-annotations, so
`@OfflineCapable` cannot add it. The exported `docs/openapi.yml` then shows which operations are
offline, which is what the PWA lint rules read.

## Idempotency

The interceptor (`@Priority(PLATFORM_BEFORE + 100)`, so ahead of `@Transactional`) joins the
caller's JTA transaction or starts one, and claims the key with `INSERT … ON CONFLICT DO NOTHING
RETURNING` into `qits_idempotency`, keyed `(caller, idem_key)` — `caller` is the `SecurityIdentity`
principal name, or `anonymous`. Postgres makes a concurrent duplicate wait on that insert until the
first transaction ends, so the method runs at most once per key.

- **Claimed**: the method runs; a 2xx answer stores status, the JSON body, `ETag` and `Location` in
  the same row, and commits with the write.
- **Already claimed**: same fingerprint, the stored answer is replayed with `Idempotency-Replayed:
  true` and the method does not run; another fingerprint, 422 `idempotency-key-reused`.
- **The method throws, or answers a non-2xx `Response`**: the transaction rolls back and the key is
  free again. A 412 is therefore never replayed, and the client retries the same key with the new
  version.

The fingerprint is SHA-256 over the method, the raw path and query, and the JSON of the entity
parameter (the one with no JAX-RS annotation). A method declared to return `Response` replays as a
`Response`; one declared to return a DTO replays by throwing `IdempotentReplay`, which
`IdempotentReplayMapper` writes unchanged — a CDI interceptor cannot return a `Response` where a DTO
is declared. A method returning nothing stores 204, a DTO 200. A plain `String` entity is stored as
its JSON, so a replay of it comes back quoted; answer DTOs.

Retention: `qits.offline.idempotency.retention` (ISO-8601 duration, default `P7D`). Each claim first
deletes at most 100 expired rows (`FOR UPDATE SKIP LOCKED`), so no scheduler is needed.

## Changed-since reads

**The change marker is the writing transaction's id, not a timestamp.** Every offline table has
`change_xid xid8 NOT NULL DEFAULT pg_current_xact_id()`, which the trigger `qits_touch_change_xid()`
sets on each `UPDATE` (in JPA: unmapped, or `insertable = false, updatable = false`). A transaction
that commits late still has an xid at or above the next reader's snapshot `xmin`; a timestamp makes
no such promise and skips the row.

`changes.page(resource, from, idColumn, since, rows)` reads one page in a `REPEATABLE READ`
transaction of its own: `select t.* from <from> t`, where `from` is a table or a parenthesized
subquery (`page(resource, from, idColumn, since, limit, rows, params…)` binds its `?`s, for a
caller-scoped read), plus the `resource`'s tombstones. `from` and `idColumn` are the service's SQL,
never a request's.

- No `since`: every row — the initial sync. Its first page carries no tombstones.
- `since`: rows and tombstones with `change_xid >= x` (after `a` when mid-paging), ordered
  `(change_xid, id)`, ids compared as text in the `"C"` collation.
- Up to `limit`, capped at `qits.offline.changes.max-page-size` (default 500). A full page answers
  `hasMore: true` and a cursor that keeps `x` and moves `a`; the last page's cursor carries the
  lowest snapshot `xmin` the run of pages saw.
- A row may come back twice across reads, which the client's upsert by id and version absorbs.
- A cursor older than `qits.offline.tombstones.retention` (default `P30D`): 410; garbage: 400.

The answer is `ChangesPage<T extends OfflineRecord>(items, deleted, nextCursor, hasMore)`, with
`Tombstone(id, version)` in `deleted`. The cursor (`ChangeCursor`) is opaque to the client:
base64url JSON `{"x": <xmin>, "a": [<xid>, "<id>"] | null, "m": <xmin>?, "t": <epoch seconds>}`.
`m` exists only mid-paging: without it, a write committing between two pages with an xid below `a`
would be skipped by both pages and by the next sync.

`Tombstones.record(resource, id, version)` upserts in the delete's own transaction, and
`Tombstones.clear(resource, id)` forgets it when the id is created again. Each `record` first purges
at most 100 tombstones past retention.

## The schema

Shipped as `META-INF/qits-offline/schema.sql`; the service copies it into its own migration.
`OfflineSchemaCheck` observes `StartupEvent` and, once any bean carries `@OfflineCapable`, fails
boot naming each missing table or function.

```sql
create table qits_idempotency (
    caller      text        not null,
    idem_key    text        not null,
    fingerprint text        not null,
    status      integer,
    body        text,
    etag        text,
    location    text,
    created_at  timestamptz not null default now(),
    primary key (caller, idem_key)
);
create index qits_idempotency_created_at on qits_idempotency (created_at);

create table qits_tombstones (
    resource   text        not null,
    record_id  text        not null,
    version    bigint      not null,
    change_xid xid8        not null default pg_current_xact_id(),
    deleted_at timestamptz not null default now(),
    primary key (resource, record_id)
);
create index qits_tombstones_changes on qits_tombstones (resource, change_xid, record_id collate "C");
create index qits_tombstones_deleted_at on qits_tombstones (deleted_at);

create or replace function qits_touch_change_xid() returns trigger
language plpgsql as $$
begin
    new.change_xid := pg_current_xact_id();
    return new;
end
$$;

-- and for each offline table:
-- alter table things add column change_xid xid8 not null default pg_current_xact_id();
-- create index things_changes on things (change_xid, (id::text collate "C"));
-- create trigger things_change_xid before update on things
--     for each row execute function qits_touch_change_xid();
```

## What it depends on

API jars at compile scope (JAX-RS, annotation, MP-config); provided: CDI, interceptor,
quarkus-narayana-jta (`QuarkusTransaction`, `StartupEvent`), quarkus-security (`SecurityIdentity`,
looked up through `Instance`), jackson-databind, pgjdbc and the JPA API. Storage is plain JDBC on the
default `DataSource`, so the module needs no Hibernate. The interceptor, mappers, filter and beans
reach a consumer through the jandex index.

## Tests

`@QuarkusTest`s against zonky's embedded postgres, through a fixture resource over one table
(`fixture_things`), with the module's own `schema.sql` applied: `IdempotencyTest` (replay, a
concurrent duplicate, reuse, failures freeing the key), `RecordVersionsTest` (`ETag`, 412, 428),
`ChangesTest` (initial read, since, paging, tombstones, 410, 400), and the plain
`OfflineSchemaCheckTest`, `ChangeCursorTest`, `RecordVersionsParseTest`. Like qits-db-core's, the
postgres-backed tests skip under root, where `initdb` refuses to run.

---

# qits-telemetry-core

## What it is

Telemetry export that carries a bearer (epic qits-428). Every service ships its spans, logs and
metrics to qits-observability's OTLP/HTTP receiver. Through the public edge, a POST to a service
vhost needs a bearer, and Quarkus' own OTLP exporter takes only **static** headers while a bearer
expires. This module swaps out all three exporters for CDI beans built with OpenTelemetry's upstream
`OtlpHttpSpanExporter` / `OtlpHttpLogRecordExporter` / `OtlpHttpMetricExporter` builders. Their
`setHeaders(Supplier<Map<String,String>>)` is asked on **every** export request, and answers
`Authorization: Bearer <current token>` from the named oidc client `quarkus.oidc-client.qits`, the
same client and the same `TokensHelper` cache-and-refresh as qits-maintenance's `PeerTokens` and
qits-docs' `DocsBearer`.

| Class | |
| --- | --- |
| `TelemetryExporters` | The three `@Produces @Singleton @Unremovable` exporters. |
| `BearerHeaders` | The header supplier the three share. |
| `OidcBearerSource` | The token: `OidcClients.getClient(<name>)` + `TokensHelper`, bounded wait. |
| `TelemetrySettings` | The `qits.telemetry.*` keys, read when the SDK builds the exporters. |
| `JdkSenderLoader` | Hands the builders the java.net.http sender by name (see Native). |

## Adoption

```xml
<dependency>
    <groupId>eu.wohlben.qits</groupId>
    <artifactId>qits-telemetry-core</artifactId>
    <version>…</version>
</dependency>
```

It brings `quarkus-opentelemetry`, `quarkus-oidc-client` and `opentelemetry-exporter-sender-jdk`,
with versions from the service's own Quarkus BOM. A service that already has the first two gains
only the sender jar.

```properties
# The receiver at its edge host is the module's default; set it only to point somewhere else.
# qits.telemetry.endpoint=https://observability.qits.${QITS_DOMAIN}/observability/api/otel

# The three signals, through the CDI exporters. `cdi` is Quarkus' default for all three. They are
# spelled out like the estate's logs keys, so that a changed default shows up as a diff.
quarkus.otel.traces.exporter=cdi
quarkus.otel.logs.enabled=true
quarkus.otel.logs.exporter=cdi
quarkus.otel.metrics.enabled=true
quarkus.otel.metrics.exporter=cdi

# The `qits` oidc client, as every peer-calling service already configures it. A service without
# one adds the block (qits-docs' application.properties is the template):
quarkus.oidc-client.qits.auth-server-url=${QITS_RESOURCE_IDP_URL:https://idp.qits.${QITS_DOMAIN}/idp}
quarkus.oidc-client.qits.discovery-enabled=false
quarkus.oidc-client.qits.token-path=token
quarkus.oidc-client.qits.client-id=${QITS_RESOURCE_IDP_CLIENT_ID:dev-<app>}
quarkus.oidc-client.qits.credentials.secret=${QITS_RESOURCE_IDP_CLIENT_SECRET:}
quarkus.oidc-client.qits.grant.type=client
quarkus.oidc-client.qits.grant-options.client.audience=qits-platform
quarkus.oidc-client.qits.early-tokens-acquisition=false
quarkus.oidc-client.qits.client-enabled=true
%dev.quarkus.oidc-client.qits.client-enabled=false
%test.quarkus.oidc-client.qits.client-enabled=false
```

**Delete** `qits.observability.url`, `quarkus.otel.exporter.otlp.endpoint` and
`quarkus.otel.exporter.otlp.protocol`. Once this jar is on the classpath, none of Quarkus' own OTLP
exporters is ever built, so those keys reach nothing, and leaving them in suggests they still do.
Keep `%dev`/`%test.quarkus.otel.sdk.disabled=true`: with the SDK off the exporters are never built,
so those profiles need neither `QITS_DOMAIN` nor an oidc client.

A service whose `quarkus.otel.traces.suppress-application-uris` names the ingest paths (qits-docs)
can keep it. It only matters to a service that receives its own exports.

## How Quarkus picks each signal up

Read from Quarkus 3.34.6's bytecode (`OtlpExporterProcessor`, `OTelExporterRecorder`, the
`*ExporterCDIProvider`s):

| Signal | Mechanism |
| --- | --- |
| traces | `quarkus.otel.traces.exporter=cdi` → the SDK autoconfigure calls `SpanExporterCDIProvider`, which composes **every** `SpanExporter` bean, inside a `BatchSpanProcessor` (`quarkus.otel.bsp.*`). Quarkus' own `LateBoundSpanProcessor` is still created, finds a `SpanExporter` bean present and stands down as the removable no-op, so each span is exported once. |
| logs | `quarkus.otel.logs.exporter=cdi` → `OtlpExporterProcessor` creates its own `LogRecordExporter` **only if bean discovery found none**. This module's producer is one, so Quarkus' is never made, and `LogsExporterCDIProvider` returns this bean (`quarkus.otel.blrp.*`). |
| metrics | Same rule as logs, through `MetricsExporterCDIProvider` (`quarkus.otel.metric.export.interval`). Cumulative temporality, the same default as Quarkus' exporter. |

So a second `LogRecordExporter` or `MetricExporter` bean in a service would be ambiguous
(`Instance.get()`), and a second `SpanExporter` would also export. This module must be the only one.

## Config

| Key | Default | |
| --- | --- | --- |
| `qits.telemetry.endpoint` | `https://observability.qits.${QITS_DOMAIN}/observability/api/otel` | The OTLP base. `/v1/traces`, `/v1/logs` and `/v1/metrics` are appended, which are `OtelReceiverResource`'s routes. |
| `qits.telemetry.bearer.enabled` | `true` | `false` is the opt-out: no Authorization header, and the oidc client is never touched. |
| `qits.telemetry.bearer.client` | `qits` | Which `quarkus.oidc-client.<name>` mints the token. |
| `qits.telemetry.bearer.timeout` | `5S` | The longest one export waits for a token that is not cached. A cached token answers at once. |
| `qits.telemetry.timeout` | `10S` | The export request's timeout. |
| `qits.telemetry.compression` | `none` | `none` or `gzip`. The receiver accepts both. |

## The opt-out

There are two services that must not send a bearer. qits-observability exports to itself on
localhost, and qits-edge has to stay internal (exception E1). Each one keeps the endpoint it
exports to today and turns the bearer off:

```properties
qits.telemetry.endpoint=http://localhost:8080/observability/api/otel
qits.telemetry.bearer.enabled=false
```

`BearerOptOutTest` proves this: every signal reaches the configured endpoint with no Authorization
header, and the stub token endpoint is never called. The other way to opt out is to not adopt at
all, which leaves Quarkus' own exporters and their `quarkus.otel.exporter.otlp.*` keys exactly as
they are.

## No token, and the bounded wait

- **No token means no header.** The export still goes out. The edge answers 401, and that 401 can
  be seen, while a batch that is dropped silently cannot. `BearerHeaders` logs **one WARN** when the
  token goes missing, giving the reason (client disabled, not configured, mint failed, timed out).
  It does not repeat the WARN until a token has come back, which it logs at INFO. All three signals
  share one supplier, so an idp outage produces one line in total, not one per signal per batch.
- **The wait is never indefinite.** `TokensHelper` returns a cached token immediately and goes to
  the idp only after expiry. That fetch is awaited for at most `qits.telemetry.bearer.timeout`. The
  JDK sender calls the supplier on its own `jdkhttp-executor` thread, never on an event loop and
  never on the thread that produced the telemetry, so a slow idp holds up one export and nothing
  else. A fetch that times out keeps running inside the helper, so the next export finds the token
  cached.

## Native

- **No reflection, no ServiceLoader.** The upstream builders normally find their HTTP sender via
  `ServiceLoader`. In a native image that lookup depends on build-time registration, and when it
  misses, the first export fails with "No HttpSenderProvider found". `JdkSenderLoader` is passed as
  the builders' `ComponentLoader` and constructs `JdkHttpSenderProvider` with `new`. That makes it
  an ordinary reachable class, and it also settles which sender is used if okhttp ever shows up.
  Every other SPI returns empty. The only other one the OTLP/HTTP builders read is the compressor
  registry, which has `gzip`/`none` built in.
- **The sender is java.net.http**, which native-image supports. The okhttp sender, which Quarkus
  excludes, would bring in kotlin. HTTPS to the edge needs native SSL. `quarkus-oidc` and
  `quarkus-rest-client` enable it (verified: their deployment processors produce
  `ExtensionSslNativeSupportBuildItem`; `quarkus-oidc-client` does not), and the `qits` client's
  own https call to the idp depends on it already. A service with neither of those extensions sets
  `quarkus.ssl.native=true`.
- **Everything is created at runtime init.** The producers run when Quarkus' OpenTelemetry SDK
  starts (RUNTIME_INIT), so no HttpClient, executor or thread is captured in the image heap. The
  beans are plain ArC beans resolved at build time. `@Unremovable` is there because the CDI
  exporter providers look the beans up programmatically.
- **How it is proven.** This repository builds no application, so it cannot build native. The
  first adopting service's gate builds the native binary and runs its `@QuarkusIntegrationTest`
  suite against it. That proves augmentation and image build. The export itself is proven by one
  IT in that service: it boots the binary with the SDK on, points `qits.telemetry.endpoint` and the
  `qits` client at a local stub (`StubPlatform` in this module's tests is the shape), and asserts a
  POST to each of `/v1/traces`, `/v1/logs` and `/v1/metrics` carrying `Authorization: Bearer`.

## Out of memory: heap dump and exit

The jar ships a native-image descriptor (qits-3684), so every native service that depends on this
module is built with these settings:

```properties
# META-INF/native-image/eu.wohlben.qits/qits-telemetry-core/native-image.properties
Args = --enable-monitoring=heapdump \
       -R:+HeapDumpOnOutOfMemoryError \
       -R:HeapDumpPath=/tmp \
       -R:+ExitOnOutOfMemoryError
```

- `--enable-monitoring=heapdump` compiles heap-dump support into the binary. Without it,
  `-XX:+HeapDumpOnOutOfMemoryError` is not even an option the binary accepts ("Could not find
  option"), so it cannot be added at run time later.
- `-R:` changes the **runtime default** of an option, so no ENTRYPOINT has to name it. The first
  `OutOfMemoryError` for lack of Java heap writes a dump to `/tmp`, then the process exits with code
  3. This happens in whichever thread hits it. A worker thread that would catch the error and keep
  the process limping along (qits-3680) never gets to its `catch`. Swarm restarts the task.
- **Dump first, then exit.** `OutOfMemoryUtil.reportOutOfMemoryError0` (substratevm) writes the
  dump synchronously and calls `exit(3)` only after it returns. The proof below found every dump
  complete.

**Why a descriptor and not a `quarkus.native.*` key.** A default in this module's
`microprofile-config.properties` sits at ordinal 100. A service that sets the same key in its
`application.properties` (250) replaces it, it does not add to it. qits-maintenance sets
`quarkus.native.additional-build-args-append`, and qits-projects and qits-system (also qits-ci-daemon)
set `quarkus.native.additional-build-args`. native-image instead merges the `Args` of every jar's
`META-INF/native-image/**/native-image.properties` with its command line. Whatever a service passes
is added to these, and it cannot cancel them by accident. qits-maintenance's own
`-R:+ExitOnOutOfMemoryError` (qits-3036) is now redundant but harmless.

**Who gets it.** Each service gets it with the qits-maintenance bump that moves it to this version.
No service repository changes. qits-observability-service does not depend on this module, so it does
not get it. A service that wants different behaviour overrides it on its ENTRYPOINT at run time:
`-XX:-ExitOnOutOfMemoryError`, `-XX:-HeapDumpOnOutOfMemoryError`, `-XX:HeapDumpPath=<dir>`.

**Where the dump lands.** `/tmp/svm-heapdump-<pid>-OOME.hprof` (mode 0600), inside the dead task
container's writable layer. The dump goes to `/tmp` because the images run as UID 1001 and `/work`
is owned by root. The pid is the one inside the container. A binary started by an exec-form
ENTRYPOINT with no init is pid 1, so expect `svm-heapdump-1-OOME.hprof`. Swarm keeps exited task
containers up to its task-history limit (5 by default). qits-deployments sets no limit and prunes
nothing, so the dump survives the restart. A named volume would have needed a `volumes:` line in
every service. That was rejected for that reason.

**Size.** The dump holds the heap in use when the error is thrown, plus the image heap (9.6 MB
for the probe below; a service's is the "image heap" line of its native build output). It is
written to disk, not held in memory. A native image sizes its max heap at 80% of the
container's memory limit (≈205 MB at 256m). Where the ENTRYPOINT sets
`-XX:MaximumHeapSizePercent=50` (qits-idp, qits-certificates, qits-events) it is 50% (≈128 MB at
256m). Measured with a probe that holds 1 MiB arrays until it runs out (Mandrel 25.0.5.1):

| `-Xmx` | dump | |
| --- | --- | --- |
| 32m | 43 MB | |
| 64m | 78 MB | |
| 128m | 144 MB | |
| 205m | 261 MB | 80% of a 256m limit |
| 256m | 312 MB | |

The probe's live heap came out at or slightly above `-Xmx`, which is why the dump is larger than the
max heap. Budget about 1.1–1.3 × the max heap, plus the image heap, of disk per dump in the
container's writable layer.

**How to read one.** `qits targets docker` cannot, because it only answers for the target runner's
own containers. A person with docker on the swarm node does:

```sh
docker ps -a --filter name=<application> --format '{{.ID}} {{.Status}} {{.Names}}'
docker logs <id>        # the OOM, the dump and the exit (below)
docker cp <id>:/tmp/svm-heapdump-<pid>-OOME.hprof .
```

Open the file in VisualVM or Eclipse MAT. The log ends like this:

```
Dumping heap to /tmp/svm-heapdump-24468-OOME.hprof ...
Heap dump file created [43194348 bytes in 0.231 secs]
Terminating due to java.lang.OutOfMemoryError: Garbage-collected heap size exceeded. Consider increasing the maximum Java heap size, for example with '-Xmx'.
```

**How it is proven.** This repository builds no application, so the proof was made by hand with
Mandrel 25.0.5.1 (jdk-25). The built `qits-telemetry-core` jar went on the classpath of a plain
`main` probe, and `native-image --verbose` showed the descriptor's four arguments taken from the
jar. The probe ran out of memory twice: once on the main thread, and once in a worker thread that
catches the error while main waits on. Both times it wrote a complete hprof
(`JAVA PROFILE 1.0.2`, ending in `HEAP_DUMP_END`) and exited 3. The same probe built without the
jar printed no dump, and in the worker case it kept running and exited 0. Note that
`-XX:PrintFlags=` lists an option's declared default, not the one set with `-R:`, so it still shows
these options as disabled. Their behaviour is the proof. qits-maintenance-service has built with
`-R:+ExitOnOutOfMemoryError` on Mandrel jdk-25 since qits-3036.

## Tests

`./mvnw -pl qits-telemetry-core verify`. `TelemetryExportTest` runs a full Quarkus application
against `StubPlatform`: a JDK `HttpServer` serving the idp's token endpoint, which hands out
two-second tokens, and the OTLP ingest, which records each POST with its Authorization header. It
checks that the three beans are the only exporters, that each signal reaches its path with the
current bearer, and that a token refreshed after expiry is on the next export. `BearerOptOutTest`
covers the opt-out. `BearerHeadersTest` covers the supplier against a token that changes on
command: refresh, no token → no header with a single WARN, a second outage warns again, and a
throwing source.

---

# qits-trust-core

## What it is

The platform's trust anchors as a bean (epic qits-2524). qits-certificates serves the PEM bundle of
its CA certificates (every PENDING, ACTIVE and RETIRING one, ACTIVE first) on `GET
/certificates/api/anchors`. Every service that creates containers hands that bundle to them as env
`QITS_TRUST_ANCHORS`, and this module is how it gets the bundle.

```java
@Inject TrustAnchors anchors;

anchors.envEntry().ifPresent(e -> env.put(e.getKey(), e.getValue()));
```

| Class | |
| --- | --- |
| `TrustAnchors` | The `@ApplicationScoped` bean. `Optional<String> pem()` is the bundle last fetched; `Optional<Map.Entry<String,String>> envEntry()` is `QITS_TRUST_ANCHORS=<pem>`. Both are empty before the first good fetch. Neither one ever throws or blocks. |
| `AnchorPoller` | One fetch, and the bundle it leaves behind. |
| `AnchorBundle` | The gate a body passes before it is taken. |
| `OidcBearerSource` | The bearer: `OidcClients.getClient(<name>)` + `TokensHelper`, bounded wait. This is qits-telemetry-core's class, copied rather than shared so that neither module depends on the other. |
| `TrustSettings` | The `qits.trust.*` keys, read once at startup. |
| `PlatformTrust` | Trust in the platform CA for the service itself (qits-2757): the JDK default trust or the live anchors, as an `X509TrustManager`, an `SSLContext` and Vert.x `TrustOptions`. See [platform trust](#platform-trust-in-the-service-itself). |
| `WorkloadCertificate` | The service's own workload client certificate (qits-2758), opt-in: held in memory, renewed in the background, offered as a rotating key manager, an `SSLContext` and Vert.x `KeyCertOptions`. See [the workload certificate](#the-services-workload-certificate). `WorkloadKeeper` (renewal), `WorkloadClient` (one issuance), `WorkloadCsr` (the hand-encoded PKCS#10) and `WorkloadSettings` are its parts. |

## Adoption

```xml
<dependency>
    <groupId>eu.wohlben.qits</groupId>
    <artifactId>qits-trust-core</artifactId>
    <version>${qits.trust-core.version}</version>
</dependency>
```

It brings `quarkus-oidc-client`, `quarkus-arc` and `qits-http-core` (same version as this module). `qits-http-core` is linked in `release.yml`, not bundled: the published pom depends on that release of it.
The Quarkus versions come from the service's own Quarkus BOM. The first adoption gets no maintenance
bump, so each consumer pins the version itself.

Nothing needs configuring in a deployed service that already has the `qits` oidc client (see the
block in qits-telemetry-core's Adoption above) and `QITS_DOMAIN`. The test profile turns it off:

```properties
%test.qits.trust.enabled=false
```

A `%dev` profile without a domain needs nothing. It logs one INFO and stays empty.

## Behaviour

- **At startup, without blocking boot.** A `StartupEvent` observer schedules the first fetch at
  once on a daemon thread of its own (`qits-trust-anchors`) and returns. Each fetch schedules the
  next one only after it finishes, so two fetches never overlap. **While no bundle is held yet**
  the next fetch comes after `qits.trust.initial-retry` (30s). This covers a cold boot where
  qits-certificates comes up after the creator, which would otherwise wait a full poll without
  trust. **Once a bundle is held** the pause is `qits.trust.poll` (10m), and a failure from then on
  keeps the bundle and waits the full poll.
- **The request.** `GET <qits.trust.anchors-url>` with `Accept: application/x-pem-file`,
  `Authorization: Bearer <token>`, and `If-None-Match: <ETag>` of the bundle currently held. The
  client is a JDK `HttpClient` wrapped with `QitsHttpClients`, so it carries trace context and
  `X-Qits-Caller` and rides out an edge switchover. It never follows a redirect.
- **The answer.** A `200` whose body passes `AnchorBundle` is taken, together with its ETag. A
  `304` means the bundle held is current. A `401` to a request that carried a bearer is retried
  **once, in the same poll, with a freshly minted token** (qits-2815), so a token refused at its
  `exp` or under a key the idp has replaced costs nothing. **Anything else keeps the bundle held
  exactly as it was**: another status, a refused body, a connection failure, a timeout, a second
  401.
- **Validation.** The body must parse with the JDK's `CertificateFactory` as at least one X.509
  certificate, and every certificate in it must be a CA (`basicConstraints` CA:true). A leaf, a mix
  of CAs and a leaf, an error page answered 200, or an empty body are all refused. Containers only
  ever receive trust anchors.
- **Logging.** The first failure after a success (or since start) is **one WARN**. It gives the
  reason, and also the bearer's reason when the request went without one. Later failures in the
  same streak are DEBUG. The next success logs **one INFO**. A first or changed bundle logs an
  INFO with its size and ETag.
- **Blank `QITS_DOMAIN`.** The default URL cannot be resolved. The bean logs one INFO, makes no
  request, and stays empty. Creators then leave the variable out. An explicit
  `qits.trust.anchors-url` does not need a domain.
- **Off.** `qits.trust.enabled=false` means no thread, no request and no oidc client. Nothing is
  logged above DEBUG.

## The bearer

The anchors door is `@PermitAll` in qits-certificates. The service itself is `exposure: private`,
though, so **the edge answers 401 to a request without a bearer**. Every fetch therefore carries
the token of the named oidc client `quarkus.oidc-client.<qits.trust.bearer.client>` (default
`qits`), which every creator service (qits-deployments, qits-workspaces, qits-ci, qits-agents,
qits-projects) already configures for its peer calls. A token is minted, cached, and renewed **30
seconds before its `exp`** (or the client's `refresh-token-time-skew`, if longer), and a fetch
waits at most `qits.trust.bearer.timeout` for one that is not cached. Quarkus' `TokensHelper`,
which this used before, renews only once `now > exp` in whole seconds, so in the exp second it
handed out a token every resource server refuses: a ten-minute poll against an idp token of one
hour landed in that second on every sixth fetch, an hourly 401 (qits-2815). The workload
certificate door's call (`WorkloadClient`) retries a 401 once with a fresh token too. The client is looked up lazily through `OidcClients`, never injected, so a consumer that
switches the module or the bearer off does not have to configure a client. A token that cannot be
minted does not raise an exception. The fetch goes out without a header, the edge's 401 counts as
the failure, and the WARN names both.

`qits.trust.bearer.enabled=false` sends no header and never touches the oidc client. It is meant for
a caller that reaches the door without going through the edge.

## Platform trust in the service itself

`TrustAnchors` hands the bundle to containers a service creates. `PlatformTrust` (epic qits-2626,
qits-2757) makes the service itself trust it, which a native binary otherwise never does: it embeds
the JDK `cacerts` at build time and ignores `/etc/ssl`, so what `qits-trust-init` writes into a
container's stores does not reach it.

```java
@Inject PlatformTrust trust;

HttpClient.newBuilder().sslContext(trust.sslContext())                       // JDK, QitsHttpClients
new HttpClientOptions().setSsl(true).setVerifyHost(true)
    .setTrustOptions(trust.trustOptions())                                   // Vert.x
```

- **What it trusts.** A chain is accepted when the JDK default trust accepts it (the public CAs) or
  when it chains to an anchor in force. The anchors are `TrustAnchors`' live bundle once a fetch
  has succeeded, and until then `QITS_TRUST_ANCHORS`, which every creator puts in the container's
  environment. A bundle that does not parse keeps the anchors held before it.
- **Rotation needs no restart.** Every full handshake reads the anchors in force, rebuilt only when
  the PEM changes. A resumed TLS session is not checked again, as with any JSSE trust manager.
- **Hostnames are still checked.** It is a plain `X509TrustManager`, so JSSE adds endpoint
  identification whenever the client asks for it. The JDK `HttpClient` always asks; with Vert.x,
  set `setVerifyHost(true)`.
- **The JVM default is left alone.** It never calls `SSLContext.setDefault` and never sets
  `javax.net.ssl.trustStore`. That property would need a file written before start and would freeze
  trust at start. A service hands this context only to the clients that dial platform-CA endpoints.
- **`anchorsOnly()`** is the same live bundle without the public CAs. It is for a server that takes
  client certificates from platform workloads only, such as qits-egress's TLS listener.
- **Without `TrustAnchors` running** (`qits.trust.enabled=false`, a blank domain), the seed alone
  decides. Without either, only the public CAs are trusted.

## The service's workload certificate

`WorkloadCertificate` (epic qits-2626, qits-2758) holds a short-lived client certificate for the
application the service's `qits` oidc client is, from qits-certificates' workload door (qits-2756).
It lives in **qits-trust-core**, not a module of its own: it needs this module's bearer, HTTP
client and `PlatformTrust`, and every service that wants it already has them.

```properties
qits.workload-certificate.enabled=true
```

```java
@Inject WorkloadCertificate workload;
@Inject PlatformTrust trust;

HttpClient.newBuilder().sslContext(workload.sslContext())                    // JDK, mutual TLS
new HttpClientOptions().setSsl(true).setVerifyHost(true)
    .setKeyCertOptions(workload.keyCertOptions())
    .setTrustOptions(trust.trustOptions())                                   // Vert.x client
new HttpServerOptions().setSsl(true)
    .setKeyCertOptions(workload.keyCertOptions())                            // a TLS listener
    .setClientAuth(ClientAuth.REQUEST).setTrustOptions(TrustOptions.wrap(trust.anchorsOnly()))
workload.current()     // Optional<Current>: certificate, chain, serial, principal, notAfter; no key
```

- **Opt-in, off by default.** Off, it makes no thread and no request, and the key manager
  presents nothing.
- **At boot, without blocking it.** A daemon thread (`qits-workload-certificate`) makes an EC P-256
  key in memory and POSTs only its CSR to `qits.workload-certificate.url` with the `qits` client's
  bearer (`qits.trust.bearer.client`, the same `OidcBearerSource` the anchors use). The CA decides
  the principal from that bearer: `application:<app>`, with the wire alias `<env>-<app>` as a DNS
  name and EKU serverAuth beside clientAuth, so a TLS listener can serve the same certificate.
- **Renewal** at 2/3 of the remaining life, ±10% jitter (about 16 h for the CA's 24 h). **Every
  renewal makes a new key.** A failure retries after `retry` (30s), doubling per failure in a row
  up to `retry-max` (10m), and **keeps the certificate held until its notAfter**; after that it is
  dropped and the key manager presents nothing, so a client handshakes without one and falls back
  to its bearer.
- **Rotation.** `keyManager()` is one instance that always presents the pair held now (alias
  `qits-workload`), so every context built on it picks up a renewal on its next full handshake.
  `sslContext()` bounds resumed client sessions to an hour, which is far inside the renewal, so
  a session made with an old pair is not resumed for long.
- **The key never leaves the process.** It is never written to disk, never logged, never in
  `current()` or any answer. Only the CSR goes out. The answer is checked: its certificate must be
  for the key that was sent.
- **Logging.** One INFO per issue (principal, serial, notAfter), one WARN per failure streak (the
  reason, and whether a certificate is still held), and one INFO when issuance recovers.
- **Blank `QITS_DOMAIN`.** One INFO, no request, nothing held.

## Config

| Key | Default | |
| --- | --- | --- |
| `qits.trust.enabled` | `true` | `false` switches everything off. |
| `qits.trust.anchors-url` | `https://certificates.qits.${QITS_DOMAIN}/certificates/api/anchors` | The anchors door. |
| `qits.trust.poll` | `10m` | The pause between fetches once a bundle is held. |
| `qits.trust.initial-retry` | `30s` | The pause between fetches while no bundle is held yet (never fetched successfully). |
| `qits.trust.timeout` | `10S` | One fetch's request timeout. |
| `qits.trust.bearer.enabled` | `true` | `false` sends no Authorization header. |
| `qits.trust.bearer.client` | `qits` | Which `quarkus.oidc-client.<name>` mints the token. |
| `qits.trust.bearer.timeout` | `5S` | The longest one fetch waits for a token that is not cached. |
| `qits.workload-certificate.enabled` | `false` | `true` keeps the service's workload certificate. |
| `qits.workload-certificate.url` | `https://certificates.qits.${QITS_DOMAIN}/certificates/api/workload-certificates` | The workload certificate door. |
| `qits.workload-certificate.timeout` | `10S` | One issuance's request timeout. |
| `qits.workload-certificate.retry` | `30S` | The first pause after a failure; it doubles per failure in a row. |
| `qits.workload-certificate.retry-max` | `10M` | The longest pause after a failure. |

The defaults come from the config source `TrustDefaults` (registered in
`META-INF/services/io.smallrye.config.ConfigSourceFactory`), at ordinal `Integer.MIN_VALUE + 1000`,
the same place as qits-ingress-core's `DirectIngress`: above Quarkus' and the config mappings'
defaults, below every other source. **Any key the service sets wins, in either build**: a line in
`application.properties` (250 on the JVM; in a native image Quarkus records the file into "Runtime
Values" at ordinal 0), an environment variable, a system property or a source of its own. Up to
2026.1208.172458 the defaults shipped in `META-INF/microprofile-config.properties` at ordinal 100, so
in a native image they beat the service's own `application.properties` (qits-3457).

## Native

- **Everything is created at runtime.** The HttpClient, the executor and its thread are created in
  the `StartupEvent` observer. The `CertificateFactory` is created per validation. No static holds
  any of them, and there is no `SecureRandom` either, so nothing ends up in the image heap.
- **No reflection, no extension.** It uses plain ArC beans, a JDK `ScheduledExecutorService` and
  `java.net.http`, which native-image supports. There is no quarkus-scheduler, so a consumer needs
  no extra config. The SUN provider's X.509 `CertificateFactory` is available in native images.
- **HTTPS needs native SSL.** As in qits-telemetry-core: `quarkus-oidc` and `quarkus-rest-client`
  enable it, and every creator service has at least one of them. A service with neither sets
  `quarkus.ssl.native=true`.
- **`PlatformTrust` holds nothing static.** The JDK default trust manager, the anchors' key store
  and every `SSLContext` are built at runtime, on first use. `ChainNativeSafetyTest` (in
  qits-auth-core) scans every main class of this module for a static `Random` as well.
- **`WorkloadCertificate` holds its key in memory, never statically.** The key, its
  `KeyPairGenerator` and the `SecureRandom` it is seeded with are made per attempt at run time; the
  jitter is `ThreadLocalRandom` at the call. The CSR is DER-encoded by hand, so no consumer needs
  Bouncy Castle (it is a test dependency here only). `ChainNativeSafetyTest` covers these classes.
- **Proven where it is adopted.** This repository builds no application. The first creator's native
  gate proves the image build. For `PlatformTrust`, that is the first service that dials a
  platform-CA endpoint: qits-egress's self-check and qits-edge (epic qits-2626).

## Tests

`./mvnw -pl qits-trust-core -am verify`.
- `AnchorPollerTest` runs against `FakeCertificates`, a JDK `HttpServer` that answers 304 the way
  `AnchorsResource` does. It covers: the first fetch with Accept and bearer; If-None-Match on the
  next fetch, where a 304 keeps the bundle; a changed bundle; a failure that keeps the last value
  and WARNs once per streak, then INFO on recovery; an unreachable door; an invalid body; a non-CA
  certificate; no token, which sends no header and puts the reason in the WARN; a throwing bearer
  source; and a body without an ETag.
- `AnchorBundleTest` covers the gate.
- `TrustSettingsTest` covers the shipped defaults under a real SmallRye config, including a blank or
  missing `QITS_DOMAIN`.
- `TrustAnchorsScheduleTest` uses short durations against `FakeCertificates`. While the bundle is
  empty it retries at the `initial-retry` pace, then once a bundle is held it waits the hour-long
  poll. A failure after a bundle is held keeps it and waits the poll, not the retry.
- `TrustAnchorsStartTest` covers the blank domain (one INFO, empty) and the switched-off bean.
- `TrustAnchorsTest` boots Quarkus against the fake door and a stub idp. It proves that the startup
  fetch carries the `qits` client's minted token and becomes the env entry.
- `TrustAnchorsDisabledTest` proves that `enabled=false` asks neither the door nor the idp.
- `PlatformTrustTest` runs real TLS handshakes against a JDK `HttpsServer` with openssl fixtures
  (two test CAs and their `localhost` servers, under `platform-trust/`). It covers:
  - a server signed by an anchor is trusted, and without an anchor it is refused;
  - the seed is used until the live bundle arrives;
  - a rotated bundle is trusted by the same context;
  - the hostname is still checked;
  - a bundle that does not parse keeps the anchors held;
  - public roots are still trusted, and `anchorsOnly()` refuses them;
  - the JVM default context is unchanged.
- The workload certificate (qits-2758), against `TestCa`, a Bouncy Castle stand-in for the door
  made at run time:
  - `WorkloadCsrTest`: the hand-encoded CSR parses and verifies, carries the key and nothing else;
  - `WorkloadKeeperTest`: renewal at 2/3 with ±10% jitter; a new key per renewal; the backoff
    from 30 s doubling to 10 min, reset by a success; an outage keeps the certificate until its
    notAfter; one INFO per issue, one WARN per streak, and no key or CSR in any line; a
    certificate for another key refused; and a real mutual-TLS handshake where the server sees the
    certificate held now, before and after a renewal;
  - `WorkloadClientTest`: the bearer and the CSR go out, a 403's reason comes back, no bearer
    asks nothing, an unreachable door is a reason;
  - `WorkloadCertificateTest` boots Quarkus opted in against `FakeWorkloadDoor` and its stub idp,
    and holds the application's certificate within seconds; `WorkloadCertificateOffTest` proves
    the default asks nothing and presents nothing;
  - `WorkloadSettingsTest` covers the shipped defaults.

There is no consumer pact row yet. qits-certificates recorded only the JSON form of `getAnchors`,
and that form carries no PEM.

---

# qits-ingress-core

## What it is

What a service needs to take requests itself, without the edge in front of it: TLS on 443 from
the deployer's certificate files, a gate that accepts every platform credential form, the docker
`/token` realm, a browser session gate, CORS, the WebSocket bearer subprotocol, the `X-Qits-*`
strip, and 421 for a host the service does not serve. The rules and their tests are ported from
qits-edge-service (`EdgeAuth`, `IdpGrants`, `IdpKeys`, `EdgeSessions`, `EdgeCors`,
`EdgeWebSocketBearer`, `EdgeHeaders`, `MisdirectedConnections`), so a client sees the same answers
it saw from the edge.

**The deployer decides, at run time.** `tls: wildcard` in the service's `deployments.yml` makes
the deployer set `QITS_TLS_CERT_FILE` and `QITS_TLS_KEY_FILE` (swarm secrets at
`/run/secrets/qits-tls.crt|key`, or the mount `/run/qits/tls/lets-encrypt.crt|key` as fallback)
and `QITS_SERVED_HOSTS`. With both file variables set, `DirectIngress` turns on direct ingress.
Without them the jar adds no route, binds no port and changes no header: the service behaves
exactly as without it. Nothing is decided at build time, so one image, the native one included,
serves behind the edge today and directly later.

There is no bypass switch: a gate that is on always checks against idp, and the suites run
against qits-service-mock's `MockIdp`.

It adds one Vert.x route at order -1500, ahead of Quarkus' CORS, authentication and authorization.
It does not depend on quarkus-oidc: it checks JWTs itself, offline, against idp's key set. The
service's own oidc tenant still validates the `Authorization: Bearer <JWT>` the gate hands on.

## What direct ingress turns on

| Part | What it does | Turn it off with the setting |
| --- | --- | --- |
| TLS | Port 443 from the TLS configuration `qits-wildcard`. The files are read again once a minute (`qits.ingress.tls.reload-period`); a changed pair is swapped in place, and open connections keep the old one. A file that cannot be read keeps the served pair and logs a WARN. The plain port stays as it is. | `QITS_INGRESS_TLS_ENABLED=false` turns off all of direct ingress |
| The gate | On both ports. Health (`/q/health/*`) stays open, which the deployer's probe on `localhost:8080` needs. See "The gate" below. | `QITS_INGRESS_AUTH_ENABLED=false` (the realm and the session gate go with it) |
| CORS | For the platform's private https pages (see "Private pages"), with credentials, and loopback pages, without. | `QITS_INGRESS_CORS_ENABLED=false` |
| 421 | A TLS request for a name not in `QITS_SERVED_HOSTS` gets 421, and an HTTP/2 connection a GOAWAY. The plain port is not checked. Without `QITS_SERVED_HOSTS` there is no check. | - |
| Shutdown delay | 5 s: after SIGTERM the service keeps serving while readiness reports down. | `QITS_INGRESS_SHUTDOWN_DELAY=0s` |

Settings are set with `qits deployments settings set` and apply on the next deploy. A service
keeps a part off for good in its own `application.properties`: qits-idp, which judges its own
credentials, writes `qits.ingress.auth.enabled=false`.

**Everything direct ingress adds is a default, and anything the service sets wins**, in the JVM
build and in the native image alike: a line in `application.properties`, an environment variable,
a system property, or a config source of the service's own. `DirectIngress` sits just above the
defaults of Quarkus and of config mappings (ordinal `Integer.MIN_VALUE + 1000`), so it beats only
those (`quarkus.http.ssl-port=8443`, `qits.ingress.auth.enabled=false`).

The two builds read `application.properties` differently, which is why the source sits that low.
The JVM build reads the file at run time at ordinal 250. A native image has no such source: Quarkus
records the file at build time into the source "Runtime Values", at ordinal 0. Up to
2026.1207.130104 `DirectIngress` had ordinal 150, so the service's line won on the JVM and lost in
the native image. That turned qits-idp's gate on in production while every JVM test showed it off.
`NativeResolutionTest` resolves every key both ways.

To see what a built image resolves, run it with the deployer's variables and a certificate pair,
and read where each key came from (the form qits-idp proved on its released image; the image's
entry point takes the trailing arguments):

```sh
docker run --rm -v <dir with a pair>:/run/qits/tls:ro \
  -e QITS_TLS_CERT_FILE=/run/qits/tls/<crt> -e QITS_TLS_KEY_FILE=/run/qits/tls/<key> \
  -e QITS_SERVED_HOSTS=<app>.qits.<domain> -e QITS_DOMAIN=<domain> <image> \
  -Dquarkus.http.host=0.0.0.0 '-Dquarkus.log.category."io.smallrye.config".level=DEBUG' \
  -Dsmallrye.config.log.values=true 2>&1 \
  | grep -E '(qits.ingress.auth.enabled|qits.ingress.cors.enabled|qits.ingress.shutdown.delay|qits.ingress.hosts|quarkus.http.ssl-port|quarkus.http.tls-configuration-name|quarkus.shutdown.delay) was loaded'
```

A key the service sets must name the service's source ("Runtime Values" in the native image); a
key it does not set names "qits-ingress-core direct ingress". A service that needs a database
stops after these lines; that does not matter for the check.

**Opt-in parts** stay off unless the service declares them in `application.properties`. They act
only while the gate is on, so they do nothing behind the edge:

- `qits.ingress.docker-realm=true` (registries: qits-artifacts, qits-mirror). `GET` or `POST
  /token` with a Basic credential answers `{"token","access_token","expires_in","issued_at"}`, and
  the 401 challenge becomes `Bearer realm="https://<host>/token",service="<host>"`, then
  `Basic realm="<host>"`. This is exactly what the edge sent.
- `qits.ingress.session-paths=/,/app/*` (services that serve pages). See "The session gate".
- `qits.ingress.anonymous-paths=/api/public/*,/robots.txt`. Paths a caller may reach with no
  credential, besides health. Exact paths, or `/prefix/*` for the prefix and everything below it.

## A service that keeps its own TLS port

Quarkus' HTTP server has one TLS port. A service that needs it for something else keeps it, and
opts in to a second TLS listener for the wildcard certificate. qits-certificates does: its key
listener on 8443 serves its own platform-CA certificate to the deployer, which dials
`https://<env>-qits-certificates:8443`.

```properties
qits.ingress.tls.separate-listener=true
# The service's own TLS port, as before:
quarkus.http.ssl-port=8443
quarkus.http.tls-configuration-name=<its own TLS configuration>
```

With direct ingress on, `WildcardListener` then starts a Vert.x server on
`qits.ingress.tls.separate-port` (443) with the TLS configuration `qits-wildcard`, and hands every
request to Quarkus' root handler: the same router, filters, gate, graceful-shutdown count and
endpoints as the other ports. It follows a renewal in place. `DirectIngress` sets neither
`quarkus.http.ssl-port` nor `quarkus.http.tls-configuration-name`, and 421 is checked on the
separate listener only, so the service's own TLS port keeps answering its own names (a wire alias).
The gate still holds on every port, health and the anonymous paths open.

The separate listener is no softer than the HTTP server's own TLS port, and shares nothing of its
TLS. Its options are built on a clean object from the common part Quarkus gives its own ports from
`quarkus.http.*` (idle timeout, header and initial-line limits, HTTP/2 settings, compression,
ALPN), then the `qits-wildcard` TLS configuration alone: no client certificate, no trust store, and
that configuration's cipher suites and protocols, never those of the service's own TLS
configuration.

`quarkus.http.proxy.*` on a direct listener: callers connect themselves, so nothing in front of
the listener vouches for a PROXY header or an `X-Forwarded-*` header; either would be the caller's
own claim about its address or host. The separate listener never speaks the PROXY protocol, even
with `quarkus.http.proxy.use-proxy-protocol=true`. Forwarded headers are read by Quarkus' root
handler for every port, which is why the service refuses to start with direct ingress and
`quarkus.http.proxy.proxy-address-forwarding` on (see "Config"). `quarkus.http.limits.max-connections` caps its connections, counted on this
listener alone. The body size limit and the gate sit on the router, so they hold here as on every
port. Supported WebSocket subprotocols are read from
`quarkus.websockets-next.server.supported-subprotocols`. To tell on which port a request arrived,
inject `WildcardListener` and ask `arrivedHere(request)`.

Without the opt-in nothing of this exists: no listener, and the 421 check and the server keys are
exactly as above. `SeparateListenerTest` and `NativeResolutionTest` cover it.

## Adopt qits-ingress-core: checklist

- [ ] **Add the dependency.** The library and `qits-service-mock` have separate pins:
  a library release publishes only the modules that changed, so `qits-service-mock` usually has no
  release of the library's version. Take the newest version of each that the registry holds.

  ```xml
  <dependency>
    <groupId>eu.wohlben.qits</groupId>
    <artifactId>qits-ingress-core</artifactId>
    <version>${qits.ingress-core.version}</version>
  </dependency>
  <dependency>
    <groupId>eu.wohlben.qits</groupId>
    <artifactId>qits-service-mock</artifactId>
    <version>${qits.service-mock.version}</version>
    <scope>test</scope>
  </dependency>
  ```

- [ ] **Declare the opt-in parts you need** (realm, session paths, anonymous paths), and nothing
  else. Do not set `qits.ingress.auth.enabled`, `cors.enabled`, `hosts` or `shutdown.delay` in
  `application.properties`: a line there overrides direct ingress in both directions.
- [ ] **Audit the endpoints.** Behind the edge, an endpoint with no `@RolesAllowed` relied on the
  edge's gate. Directly, the library's gate holds every path but health and the anonymous paths;
  check that is what each endpoint wants.
- [ ] **Turn Quarkus' own CORS off** (`quarkus.http.cors.enabled` absent or `false`). With both on,
  the service refuses to start. Leave `quarkus.http.proxy.proxy-address-forwarding` off too.
- [ ] **Know the build-time change:** the jar sets `quarkus.shutdown.delay-enabled=true`, a
  build-time key, in every service that adds it. With no delay set it does nothing.
- [ ] **The service's idp client must hold `qits:system`.** The gate introspects `qits_tok_`
  values and session cookies with `QITS_RESOURCE_IDP_CLIENT_ID` and `_SECRET` (the deployer injects
  them for `resources: idp:client`). Without the client every `qits_tok_` value is refused, and the
  log says so at startup.
- [ ] **Add the gate's idp rows to the service's pact with qits-idp-service.** The calls, made by
  `eu.wohlben.qits.ingress.IdpCalls`:
  - `issueToken` (`POST /idp/token`): a caller's Basic client id and secret, relayed as it came,
    for `client_credentials`; reads `access_token`.
  - `introspectToken` (`POST /idp/api/tokens/introspect`) with the service's own client: one row
    for a live token (reads `accessToken`, `expiresIn`) and one for a deleted token (reads only the
    status).
  - With session paths only: `introspectSession` (`POST /idp/api/sessions/introspect`).
  - Discovery and the key set are the rows quarkus-oidc already has.
  qits-mirror-service's `IngressIdpPactTest` makes these rows with `IdpCalls` against the pact mock
  server; copy it.
- [ ] **Expose 443 in the Dockerfile** (`EXPOSE 8080 443`). No capability is needed: Docker 20.10
  and later sets `net.ipv4.ip_unprivileged_port_start=0` in a container with its own network
  namespace, swarm tasks included, so uid 1001 binds 443. Measured on docker 29.7.2.
- [ ] **Bind the TLS test port to 0** in `src/test/resources/application.properties`:
  `quarkus.http.test-ssl-port=0`.
- [ ] **Release with `tls: wildcard`** in `.config/qits/deployments.yml`. The edge still owns the
  name and proxies to 8080 with a bearer, which the gate accepts. **The cutover** is a later
  release with `ingress: direct`; nothing changes inside the service then.

## Test it

Give the deployer's variables to the service at run time, the way a deployed image gets them: from
a `QuarkusTestResourceLifecycleManager`, never from a `QuarkusTestProfile`'s config overrides.
Overrides are read at build time too, so a test that relies on them proves nothing about one image
serving both modes. `TlsResource` and `TlsTest` in this module are the model: the resource writes
a certificate pair and returns `QITS_TLS_CERT_FILE`, `QITS_TLS_KEY_FILE`, `QITS_SERVED_HOSTS` and
`QITS_DOMAIN`.

For the gate, start `MockIdp` in a second test resource and point the module at it:

```java
return Map.of(
    "qits.ingress.idp.url", idp.baseUrl(),
    "qits.ingress.idp.issuer", idp.issuer());
```

Mint tokens with `idp.token().audience("qits-platform").groups(…).mint()`, and stub idp's token
and introspection APIs with `idp.service().stub(…)`. `GateTest` is the model for the gate's rules.

Turn a part off in a test with its dotted key (`qits.ingress.auth.enabled=false`): an environment
name such as `QITS_INGRESS_AUTH_ENABLED` maps to it only from the real environment. The one
exception is `QITS_INGRESS_TLS_ENABLED`, which `DirectIngress` reads by that name too.

## The gate

From the moment it is on, a request passes only with a credential idp vouches for, or on an
anonymous path. The credential arrives at your code as `Authorization: Bearer <JWT>`, whatever form
the caller used:

| The caller sends | The gate |
| --- | --- |
| `Bearer <JWT>` | checks it offline (RS256, issuer, expiry, audience `qits-platform`) and hands it on as is |
| `Bearer qits_tok_…`, or `Basic` with `qits_tok_…` as the password | asks idp's token introspection for the JWT behind it |
| `Basic oauth2:<JWT>` (git) | checks the JWT offline |
| `Basic <client id>:<secret>` (maven, npm, docker) | spends it at idp's token API as a `client_credentials` grant |

A refused request gets 401 with `WWW-Authenticate: Bearer realm="<host>"`, then
`Basic realm="<host>"`, and the docker error body `{"errors":[{"code":"UNAUTHORIZED",…}]}`. If idp
cannot be reached, the answer is 503 with `Retry-After: 1`, never 401: git's credential helper
erases a credential on a 401.

The gate also strips every `X-Qits-*` header, unless the caller presented a `qits:system` JWT
itself. It answers 400 for a path with a dot segment (`/a/../b`, `%2e%2e`) or an escaped slash
(`%2F`, `%5C`), so the gate and the router can never read two paths out of one request. The one
exception is an npm scoped name as a whole path segment, `@scope%2fname`, which is how npm asks for
a scoped packument: it passes the 400 but never matches an anonymous or session path, so it always
needs a credential.

The gate hands a request on exactly as paused as Quarkus received it. Quarkus resumes a request
only when a handler reads its body, so a body and a WebSocket upgrade wait while the gate asks idp
and while the service's own oidc tenant fetches idp's keys. Up to 2026.1207.121659 the gate resumed
every request it passed: while the tenant fetched keys (the first bearer after a start, or after a
key rotation, with `quarkus.oidc.jwks.resolve-early=false`), a WebSocket upgrade failed with
"Request has already been read" and got no answer, and a request body was lost, so the request hung.
`UpgradeColdTenantTest` proves both, on both ports and for every credential form.

The gate can also be turned on without TLS, with `qits.ingress.auth.enabled=true` in
`application.properties`. It then holds behind the edge too.

## The session gate

On `qits.ingress.session-paths` a request without a credential passes when its `qits-session`
cookie is live at idp. The cookie (the configured name) is read from the raw `Cookie` lines by one
strict reader: when the name appears more than once, in any spelling a lenient reader also accepts
(after `,` or whitespace, another case, a second `Cookie` line), the request has no session,
because a host under the domain can plant a second cookie that browsers send first. The session opens the page only; it writes no identity. A browser without a
session is sent to idp's login page (navigation) or gets a 401 that names it (fetch). A WebSocket
upgrade, or any method but GET, HEAD and OPTIONS, that relies on the cookie alone also needs its
`Origin` (or else its `Referer`) to be a private https page of the platform, or it gets 403.
Loopback pages never count for a cookie. Session paths need `QITS_DOMAIN` and the service's idp
client.

**Private pages** (qits-3523). CORS with credentials, the cookie check above, the WebSocket
bearer and the login return host admit only these hosts: the door `qits.<domain>`, and one
application `<app>.qits.<domain>` (one label, not `public`), https with no port (not even `:443`).
Never admitted: the apex `<domain>` and `node.<domain>` (both resolve to the public address, where
qits-public answers), qits-public's `public.qits.<domain>` and every name under it,
`Origin: null`, deeper names, and other projects' hosts. A login for any other host returns to
`qits.<domain>`, and a 401 on qits-public's host names no realm there. `PlatformHosts.PUBLIC_LABEL` is the one place the label is named.

## The WebSocket bearer

A browser cannot set `Authorization` on a WebSocket, so a page offers the subprotocols
`qits.bearer, <JWT>`. The gate moves the JWT into `Authorization` and leaves `qits.bearer`, which
your endpoint must list as supported, or the handshake fails. With websockets-next:

```properties
quarkus.websockets-next.server.supported-subprotocols=qits.bearer
```

With a plain Vert.x route, an `HttpServerOptionsCustomizer` that calls
`options.setWebSocketSubProtocols(List.of("qits.bearer"))` does the same. Only a loopback page or
one under `QITS_DOMAIN` may offer the bearer; any other gets 403.

## Config

| Key | Default | What it does |
| --- | --- | --- |
| `QITS_TLS_CERT_FILE`, `QITS_TLS_KEY_FILE` | none | Set by the deployer. Both set: direct ingress is on. The only place the certificate paths come from. |
| `QITS_SERVED_HOSTS` | none | Set by the deployer: the full names served, comma-separated. Becomes `qits.ingress.hosts`. |
| `qits.ingress.tls.enabled` | `true` | `false` keeps all of direct ingress off. `true` turns nothing on by itself. |
| `qits.ingress.tls.reload-period` | `1m` | How often the files are read for a renewal. |
| `qits.ingress.tls.separate-listener` | `false` | `true`: the wildcard certificate gets a listener of its own, and the HTTP server's TLS port stays the service's. See "A service that keeps its own TLS port". |
| `qits.ingress.tls.separate-port` | `443` | The separate listener's port. |
| `qits.ingress.domain` | `${QITS_DOMAIN}` | The platform domain. idp, the login page and the CORS and cookie rules derive from it. |
| `qits.ingress.auth.enabled` | `false`; `true` in direct ingress | The gate. |
| `qits.ingress.anonymous-paths` | none | Paths open without a credential, besides health. |
| `qits.ingress.docker-realm` | `false` | The `/token` realm. Acts only with the gate on. |
| `qits.ingress.session-paths` | none | Paths a live session cookie opens. Act only with the gate on. |
| `qits.ingress.cors.enabled` | `false`; `true` in direct ingress | CORS for the platform's private pages and loopback pages. |
| `qits.ingress.hosts` | none; `QITS_SERVED_HOSTS` in direct ingress | The names this service serves on TLS; other names get 421. |
| `qits.ingress.idp.url`, `.issuer` | from the domain | Where idp is, and what it calls itself. Set both only in tests. |
| `qits.ingress.idp.client-id`, `.client-secret` | `${QITS_RESOURCE_IDP_CLIENT_ID}`, `_SECRET` | The service's own idp client, for introspection. |
| `qits.ingress.shutdown.delay` | none; `5s` in direct ingress | Quarkus' shutdown delay. |
| `qits.ingress.shutdown.linger` | `0s` | A last wait after the delay, before the process exits. |

Cache windows, the idp call timeout and retry window, and the session cookie and login path have
keys too; `IngressConfig` lists them.

The service refuses to start on a combination that cannot work: the gate without a domain, session
paths (with the gate on) without a domain or without the service's idp client, CORS without a
domain or next to Quarkus' CORS, and the gate or TLS with
`quarkus.http.proxy.proxy-address-forwarding` on (a client could forge `X-Forwarded-Host` into the
login and realm addresses).

## Native image

Nothing to register. `DirectIngress` is a `ConfigSourceFactory` listed in
`META-INF/services/io.smallrye.config.ConfigSourceFactory`, which Quarkus wires into the generated
run-time configuration; it reads the environment when the native process starts. `WildcardTls` is
an ordinary bean with no build-time condition. No class is read by reflection.

## The certificate seam

`CertificateSource` (`PemPair current()`, `void onChange(Runnable)`) is where the certificate
comes from. The default, `FileCertificateSource`, reads the two files. A service that gets its
certificate another way (qits-3258) provides its own `@ApplicationScoped` bean of that type; the
TLS configuration and the in-place reload stay the same. It is asked only while direct ingress is
on.

`WildcardTls` is a default bean. A service that still registers its own `KeyStoreProvider` named
`qits-wildcard` (qits-mirror-service up to 2026.1207.72920, `DirectTls`) keeps its own, and the
library's steps aside. Delete such a provider when you adopt this version; nothing else changes.

---

# qits-public-core

## What it is

The Java twin of Go's `qits-integrations-golib/publicclaim` (qits-3292, qits-3523). A service that
declares public paths in `.config/qits/public.yml` claims them on qits-public, and the requests to
`https://public.qits.<domain>/<prefix>…` come to it over a session the service itself opened.

- **Through the internet, like any outside client.** It dials `public.qits.${QITS_DOMAIN}:443`:
  TLS 1.3, qits-public checked against the system's public CAs, ALPN `qits-public/1`, and the
  service's workload certificate (qits-trust-core) as the client certificate. No internal address.
- **One yamux session.** The first stream is the control stream (JSON lines): `claim` (prefixes,
  service, version, instance), then `claimed` or `refused`. Every stream qits-public opens is one
  HTTP/1.1 request. The yamux codec is this module's own (no maintained Java yamux exists); the Go
  golden files in `src/test/resources/wire` pin its bytes on both sides.
- **Requests go to the service's own HTTP port on loopback**, but nothing is spliced:
  qits-public sees public traffic in plain text and is treated as hostile. The client parses
  each request, checks it (see [What reaches the service](#what-reaches-the-service)) and sends
  exactly one well-formed HTTP/1.1 request, built anew, with `Connection: close`. The service's
  answer is copied back. So the service's own filters and auth see it like any request.
- **`goaway`** (the qits-public task is stopping): a new session is dialled after the backoff and
  the old one serves on until qits-public ends it, so a qits-public release fails no request. At
  most two sessions live (the current one and one draining); a third closes the oldest.
- **A lost or refused session, and a goaway,** are dialled again after 0.5 s, doubling to 30 s;
  the backoff starts again from 0.5 s only after a session that lasted 30 s. So a host that answers
  every claim with goaway cannot make the client spin. A ping every 30 s,
  as Go's yamux sends, notices a peer that stopped answering (10 s) without waiting for TCP.
- **Shutdown:** at the start of Quarkus' shutdown delay (or at shutdown without one) it sends
  `release`, takes requests for 1 s more, finishes in-flight ones up to 20 s, then closes.

## Adoption

```xml
<dependency>
    <groupId>eu.wohlben.qits</groupId>
    <artifactId>qits-public-core</artifactId>
    <version>${qits-integrations-quarkus.version}</version>
</dependency>
```

The claim file is the one the deployer reads. Copy it onto the classpath, so the image carries the
same file the release declared:

```xml
<build>
    <resources>
        <resource>
            <directory>src/main/resources</directory>
        </resource>
        <resource>
            <directory>${project.basedir}/../.config/qits</directory> <!-- the repository root -->
            <includes>
                <include>public.yml</include>
                <include>public.*.yml</include>
            </includes>
            <targetPath>qits</targetPath>
        </resource>
    </resources>
</build>
```

```properties
qits.workload-certificate.enabled=true
```

The module reads `qits/public.yml`, or `qits/public.<variant>.yml` when the deployer sets
`QITS_VARIANT`, as the deployer does. A native image includes those files through the module's
`META-INF/native-image/.../resource-config.json`; nothing to add.

## What reaches the service

qits-public may open any number of streams and send any bytes on them. Per stream the client:

- **serves only claimed prefixes**: a path inside one of the claimed prefixes, on a segment
  boundary (`/a/b` covers `/a/b` and `/a/b/...`, not `/a/bc`), as qits-public matches. Everything
  else answers 404 in the client and never reaches the service.
- **answers 400 before matching** for: `.` or `..` segments (also `%2e`), empty segments, `;`
  (also `%3b`), an encoded `/` or `\` (`%2f`, `%5c`), a raw `\`, control bytes, a malformed
  escape, a `%` left after decoding (double encoding such as `%252e`), bytes that are not valid
  UTF-8 (overlong forms such as `%c0%ae`), a target that is not a path (absolute URL, `*`, authority), `CONNECT`, an `Upgrade`
  header or `Connection: upgrade` (no WebSocket, no h2c), HTTP/2 prior knowledge or any version
  but HTTP/1.0 and 1.1, obs-fold, a bare CR or LF, a control byte other than HTAB (or DEL) in a
  header value, a space before a colon, Content-Length with
  Transfer-Encoding, two Content-Lengths, any Transfer-Encoding but `chunked`, and a `Trailer`
  header. **415** for any `Content-Encoding` but `identity`: the body bound counts the bytes the
  client splices, and a compressed body would grow past it in a service that decompresses. The
  header is never forwarded.
- **reads one request and nothing after it**: no pipelining, no keep-alive. A chunked body is
  decoded and sent chunked again (a chunk size is 1 to 15 hex digits, nothing else: no sign, no
  space; 400 otherwise); trailers sent without a `Trailer` header are dropped.
- **forwards an allowlist of headers**: `Accept`, `Accept-Charset`, `Accept-Encoding`,
  `Accept-Language`, `Cache-Control`, `Pragma`, `Content-Type`,
  `Content-Language`, `Cookie` (without the platform's cookies, see
  **Credentials**), `User-Agent`, `Origin`, `Referer`,
  `If-Match`, `If-None-Match`, `If-Modified-Since`, `If-Unmodified-Since`, `If-Range`, `Range`,
  `DNT`, `Upgrade-Insecure-Requests`, `Sec-Fetch-Dest`, `-Mode`, `-Site`, `-User`, `Sec-CH-*`.
  Every other header is dropped: `Forwarded`, `X-Forwarded-*`, every `X-Qits-*`, hop-by-hop
  headers, `X-Real-IP`, `Via`, `X-Original-URL`, `X-HTTP-Method-Override`, `traceparent` (a
  public caller does not join the platform's traces), and every name with `_`. One more header
  passes only when `qits.public.extra-headers` names it exactly; a wildcard, `_`, `X-Qits-*`,
  `X-Forwarded-*`, `Forwarded`, `Host`, `Authorization` or a hop-by-hop name refuses the start.
- **sets** `Host` and `X-Forwarded-Host` to the public name (`qits.public.public-host`),
  `X-Forwarded-Proto: https`, `X-Qits-Public-Prefix` to the matched prefix, `Content-Length` or
  `Transfer-Encoding: chunked` from the parsed body, and `Connection: close`.
- **holds the bounds** below. The stream cap (`max-streams` at a time) holds for the whole client,
  across every session. A new stream over it is reset at once, alone (qits-public answers that
  request 502); nothing waits for a slot, so a burst over the cap delays no other stream. A WARN `refused streams from qits-public over the cap` is logged at most once a second, with
  `refused`, `active` and `maxStreams`. There is no rate cap in the client: one shared by all users
  would let one anonymous client get everyone's streams refused. qits-public limits each address.

The yamux layer holds too. A limit that one stream can reach resets that stream only, never the
session: an anonymous client can make qits-public send any request, and must not cut the other
users of the service.

- **Admission:** a stream qits-public opens is admitted only with a free slot of the stream cap,
  and while fewer than `max-streams + 48` streams are open (a correct qits-public holds at most 32
  per session). Otherwise it is reset at once: it is never created, holds no bytes and starts no
  thread. The slot comes back when the request ends, or when the session ends first.
- **Own allowance:** each served stream and each control stream holds at most its window of
  256 KiB.
- **Per stream (reset):** more than 1024 data frames averaging under 32 bytes (a body sent in
  1-byte chunks); a stream over the accept backlog of 64. A stream buffers in one array that grows with its bytes up to the window,
  never one per frame.
- **Per session (end), only qits-public itself can cause these:** a data frame longer than the
  256 KiB window or a window update that would overflow (before anything is allocated); more than 5
  ping requests a second (burst 20); a control line over 64 KiB; a write to qits-public that blocks
  for 10 s, or a wait of 10 s for the write lock. Pings and resets are written off the reader
  thread; past 1024 waiting, one is dropped, never the session. A burst of anonymous requests
  through a correct qits-public never ends the session. When a writer is stuck, the session closes its
  socket at once (SO_LINGER 0) instead of waiting to send TLS close_notify; every stream is
  aborted, every waiter woken, and every slot of the stream cap returned, so a qits-public that
  stops reading cannot stall the client, its later sessions, or `stop()`.

No control line stops the client: one it cannot read is logged and skipped, and any failure of a
session dials again with backoff. Text from qits-public in the log is cut to 200 characters with
control characters (CR and LF among them) replaced, and these warnings are logged at most once a
second, with a count of those held back.

### A public request inside the service

The client sends every public request from the loopback address `127.0.0.2`, a source of its own.
`PublicRequestRoute` (route order -1400) marks every request from that address as public, for the
whole connection, never by a header. It fails closed: anything else on the host that connects from
`127.0.0.2` is treated as public too. An IPv4-mapped form of the address (`::ffff:127.0.0.2`, as a
dual-stack listener may report it) counts as the same source. `qits.public.target-host` must therefore be an IPv4 loopback
address; anything else refuses the start.

- a public request carries `X-Qits-Public-Prefix` with its claimed prefix, and the routing context
  key `qits.public.prefix`; a path outside every claimed prefix answers 404 here too;
- any other request loses an `X-Qits-Public-Prefix` it brought, so the header is true whenever it
  is present.

**Credentials.** A public request is anonymous, whatever it carries. The client drops
`Authorization` and keeps the platform's cookies (`qits-session`, `qits-device`, `__Host-qits-device`, names matched
without case) out of `Cookie`; other cookies pass. `Cookie` is written anew, not filtered, because
Netty (Vert.x `getCookie`, RESTEasy `@CookieParam`) parses it more leniently than a filter would:
it is parsed strictly: pairs split by `;` and at most one space; a name is `[A-Za-z0-9_-]{1,64}`
exactly (no `%`, `.`, space or other token characters, which some readers decode or turn into `_`);
a value is at most 4096 cookie-octets, optionally quoted, never decoded. Only the pairs that parse
and are not the platform's (compared without case, `_` read as `-`) are written back, as
`name=value; name=value`. A comma outside a quoted value, more than
50 pairs or more than 8 KiB yields no cookies at all. Inside the service a second route, at order
-1600, ahead of qits-ingress-core's gate (-1500) and of Quarkus' authentication, does the same for
every request from the public source address: it keeps only the headers the client sends, and
writes `Cookie` anew the same way, without the platform's cookies (and
`qits.ingress.sessions.cookie-name`, when set).
So neither a bearer nor the session cookie can authenticate a public request. With
qits-ingress-core's gate on (direct ingress), a claimed path is then served only when the service
lists it in `qits.ingress.anonymous-paths` (`/prefix/*` for a whole prefix); any other answers
401. That list is the only way to serve a claimed path; this module adds none. With the gate off,
the service's own Quarkus security decides, and sees an anonymous request. Never trust the remote
address of a request for anything.

**Quarkus' own endpoints** (health, metrics, OpenAPI, the dev UI) live under the non-application
root path. A claimed prefix that lies under it or holds it refuses the start, and `/q` is reserved
for qits-public anyway. The management interface, when on, has its own port, which the client
never dials.

## It refuses to start

- on a claim file the deployer's rules refuse (`ClaimFile`, the same rules as
  `PublicDeclarationParser`);
- on a claim file with paths and no address (`QITS_DOMAIN` blank, no `qits.public.address`);
- on a claim file with paths and `qits.workload-certificate.enabled` not `true`;
- on a duration it cannot read, or a bound that is not a positive number;
- on an extra header that is not one exact, allowed name;
- on a claimed prefix that overlaps Quarkus' non-application root path.

Without a claim file, with `claims: []`, or with `qits.public.enabled=false`, it does nothing.

## Config

| Key | Default | |
| --- | --- | --- |
| `qits.public.enabled` | `true` | `false`: nothing is claimed. |
| `qits.public.address` | `public.qits.${QITS_DOMAIN}:443` | qits-public's public name. |
| `qits.public.server-name` | the address's host | The name qits-public's certificate must carry. |
| `qits.public.variant` | `${QITS_VARIANT}` | Which claim file is read. |
| `qits.public.target-host` | `127.0.0.1` | Where the service's HTTP server listens; an IPv4 loopback address. |
| `qits.public.target-port` | `quarkus.http.port` (`quarkus.http.test-port` in tests) | Read when the first request comes. |
| `qits.public.release-grace` | `1s` | Requests still taken after `release`. |
| `qits.public.drain-timeout` | `20s` | The longest wait for in-flight requests at shutdown. |
| `qits.public.public-host` | the server name | `Host` and `X-Forwarded-Host` the service sees. |
| `qits.public.extra-headers` | none | Comma-separated exact header names that pass on top of the allowlist. |
| `qits.public.max-header-bytes` | `16384` | The request line and headers; over it: 431. |
| `qits.public.max-body-bytes` | `10485760` (10 MiB) | One body; over it: 413. |
| `qits.public.header-timeout` | `10s` | The wait for the head; then the stream is reset. |
| `qits.public.body-timeout` | `60s` | The wait for the body, after the head; then reset. |
| `qits.public.idle-timeout` | `60s` | No byte moving either way, a write that makes no progress included; then reset. |
| `qits.public.max-request-duration` | `5m` | Every request ends this long after it came, the answer included: qits-public's `QITS_PUBLIC_MAX_REQUEST_DURATION` default. |
| `qits.public.max-streams` | `64` | Streams served at a time, over every session. |

No bound can be turned off: `0`, a negative number or an unreadable value refuses the start.

So the longest answer is 5 minutes, and it must move a byte at least every 60 s: an event stream
sends a comment line (`:\n\n`) more often than that. Upgrades are refused (400), so a WebSocket
cannot pass the client. The Go client has the same numbers.

Every default is in code; the module ships no defaults file, so in both builds the service's own
line wins (`NativeResolutionTest`). Durations are parsed by the module (`500ms`, `5s`, `2m`,
`PT5S`), not by a converter, for the same reason.

## Tests

- `WireTest`: Java writes Go's control lines, and a Java session doing what the Go session did
  writes Go's bytes, as client and as server (the golden files of
  `qits-integrations-golib/publicclaim/testdata/wire`). Copy them again when Go's change.
- `PublicClaimClientTest`: the Go client's tests against `FakePublic`, a Java test double of
  qits-public speaking the real protocol: claim and request, hand-over between two clients,
  `goaway` to the next task behind a mesh, qits-public restarting, a lost session, a silent peer, a refused claim,
  a server outside the trusted roots, release with a request in flight, a refused upgrade, 502
  when the service does not listen, and no internal address in the sources.
- `HostileHostTest`: a hostile qits-public against every rule of "What reaches the service": paths
  outside the prefixes, ambiguous paths, pipelining and smuggling, upgrades and foreign targets,
  forged headers, trailers, every bound and stream cap, and hostile yamux frames.
- `GuardSettingsTest`: the bounds' keys and the refusal of a claim over Quarkus' own endpoints.
- `PublicClaimsTest` (QuarkusTest): the claim file from the classpath, the claim at startup, a
  request to the application's own REST endpoint, the public mark and a forged one dropped.

---

# qits-service-mock

Recording mocks of platform services for cross-service integration tests — the far side of any
service-to-service interaction, assertable on both ends: the consumer under test acted on the
response, and the mock's recordings prove this side served it.

```xml
<dependency>
    <groupId>eu.wohlben.qits</groupId>
    <artifactId>qits-service-mock</artifactId>
    <version>…</version>
    <scope>test</scope>
</dependency>
```

Deliberately **not a Quarkus module**: it backs `@QuarkusIntegrationTest` test profiles, which run
in a plain JVM before and beside the launched application. JDK `com.sun.net.httpserver` + JCA, one
Jackson dependency.

## MockService — the generic core

Faking a service is usually **no code at all**: stub the routes the consumer will call, point the
consumer's config at `baseUrl()`, assert the recordings afterwards. Unknown paths answer 404 *and
are recorded* — "the consumer called the wrong path" is as assertable as the happy path.

```java
MockService projects = MockService.start("qits-projects");
projects.stub("GET", "/projects/api/names/qits/my-repo", Map.of("repositoryId", id));
// ... boot the consumer against projects.baseUrl(), drive it ...
projects.recordedRequests();   // did it resolve the name? what did it send?
```

A recording is `RecordedRequest(method, path, query, status, at, headers)`. `query` is the **raw**
query string — verbatim, never decoded or parsed, `null` when the URI carried none, and never part
of `path`. `status` is what this side answered: the matched stub's status, or 404 for a route no
stub matched — which is what lets a recording alone say *which* answer the consumer acted on (and
what a diagram generated from recordings labels its edges with).

A service only earns a named class when it has behavior canned JSON cannot fake. There is one so
far: `idp.MockIdp` below. Write the next one the same way — `MockService` plus only the genuinely
service-specific part, in its own subpackage.

**The `QuarkusTestProfile` pattern**: a test profile is instantiated in more than one classloader,
so `ensureStarted(name)` starts once per JVM per name and parks the port in a system property;
`attach(name)` — from any classloader — rebuilds a handle. Recordings are read back over the
mock's own `/__mock/requests` control endpoint (itself excluded from recording), so every handle
sees the same live list. Only the owning instance can `stub(...)`.

## idp.MockIdp — the one specialization

The mock of qits-platform-idp: a `MockService` plus key material. It generates an RSA keypair,
stubs `GET /idp/jwks` (shaped exactly like the real `idp/control/Jwks`, leading-zero stripping
included) and a minimal `/idp/.well-known/openid-configuration`, and mints RS256 tokens signed by
that keypair. The compact JWS is hand-assembled (~40 lines, JCA only) and its correctness pinned
by a self-test verifying through jose4j — the library quarkus-oidc itself is built on.

```java
MockIdp idp = MockIdp.start();                       // or ensureStarted()/attach() — same pattern
String url = idp.baseUrl();                          // -> quarkus.oidc.auth-server-url
String token = idp.token()
    .subject("qits-ci").audience("qits-platform").groups("qits:system").mint();
idp.recordedRequests();                              // did the service fetch /idp/jwks?
idp.service();                                       // the underlying MockService, for more stubs
```

Negative-test levers on the builder: `signedByUnknownKey()` (a stranger's signature),
`kid("no-such-kid")`, `ttl(Duration.ofMinutes(-5))` (already expired), a wrong `audience(...)`.
`ensureStarted()` additionally parks the encoded keypair in system properties, so an attached
handle signs with the same key the served JWKS published.

---

# qits-pact-consumer

The one golden-master reader for Java consumers (ticket qits-1149). Add it in test scope, next
to each provider's `eu.wohlben.qits:<app>-golden-masters` jar:

```xml
<dependency>
    <groupId>eu.wohlben.qits</groupId>
    <artifactId>qits-pact-consumer</artifactId>
    <scope>test</scope>
</dependency>
```

A row names the recorded answer and what the consumer reads of it. Method, path, query and
request body come from the recording:

```java
static final GoldenMasters IDP = GoldenMasters.of("qits-idp-service", "qits-idp");
static final GoldenInteraction JWKS =
    GoldenInteraction.of(Trigger.operation("listThings"), "a published signing key", "getJwks")
        .consumes("keys[].kid", "keys[].n");     // body paths; none = status only
        // .header("Authorization", "{authorization}")  a request header from a state param
        // .readsHeader("Git-Commit-Sha")              a response header the consumer reads
static final GoldenInteraction DISCOVERY =
    GoldenInteraction.of(Trigger.operation("signIn"), "a realm", "getDiscovery")
        .consumes("issuer", "jwks_uri")
        .exact("issuer");                         // the recorded value, compared as equal
static final ConsumerPact PACT = ConsumerPact.of("my-repository", IDP, JWKS, DISCOVERY);

@Test @Disabled("needs provider state 'a published signing key' for getJwks in qits-idp-service")
void readsTheKeys() { PACT.run(JWKS, (url, recorded) -> /* the real client against url */); }

@Test void theCommittedPactIsWhatTheRowsWrite() { PACT.compareOrWritePactFile(); }
```

- Every value the row reads is matched by type. `.exact(path)` binds the recorded value
  instead (`issuer`, `"error": "invalid_client"`). The path uses the `consumes` spelling, must
  lie at or beneath a consumed path, and must not cross an array or a keyed object.
- Several providers on one classpath: each index is picked by its `provider` field.
- A row whose state the provider has not recorded is left out of the pact file, and `run` fails
  with `needs provider state '<state>' for <operationId> in <provider>`, the sentence its
  `@Disabled` carries. Delete `@Disabled` once the provider records it.
- `compareOrWritePactFile` compares `pacts/<consumer>_<provider>.json` in the repository root;
  `-Dgolden.update=true` rewrites it. While no row is recorded and no file exists, it is skipped.

**A call a library makes on the consumer's behalf** (ticket qits-1163) is still pacted by the
service that consumes the answer, not by the library: that service stays `consumer`, and
`PACT.via(new Via(repository, artifact, version))` names the library — its repository
(`qits-eventstream-javalib`), its maven coordinate (`eu.wohlben.qits:qits-eventstream`), and the
version the consuming service pins. With a via set, the committed file gets a third part —
`pacts/<consumer>_<library-repo>_<provider>.json` — and every interaction's
`comments.references.qits-via` carries `{repository, artifact, version}` beside `qits-call` and
`qits-trigger` (`qits-trigger.app` still names the consumer, never the library). The one
exception: a client the provider publishes from its own repository (`qits-containers-client`
from `qits-containers-service`) names the same repository as the provider, so the file keeps the
plain two-part name — writing the provider's repository twice would say nothing a two-part name
does not already say.

Every via row is pacted with the version the consuming service *currently* pins, so a
qits-maintenance bump of that library is not a contract change — only the committed file's label
can lag until this runs locally again. `compareOrWritePactFile` masks `qits-via.version` on both
sides before comparing: when that is the only difference, it rewrites the committed file in
place (no `-Dgolden.update` needed) and prints `via version refreshed <old> → <new>` instead of
failing. Any other difference, even one that also touches the version, still fails as before.
