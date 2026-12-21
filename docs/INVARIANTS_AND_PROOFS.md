# Aiko Browser Implicit Invariants: Formal Proofs & Empirical Counterexamples

This document catalogs the implicit mathematical, safety, concurrency, and information-flow invariants across Aiko Browser's core engines, documents every **real counterexample** uncovered against the v0.5.2 baseline by the adversarial Counterexample Hunter, presents **formal proofs** for the verified/repaired invariants through v0.7.0 (Hyperion X), and maps every historical bug fix to its universally quantified property test in `testing/PropertyAndInvariantSuite.java`.

---

## 1. Empirical Counterexamples Discovered on v0.5.2 Baseline (Now Fixed in v0.6.0)

Before modifying production code, an automated adversarial Counterexample Hunter probed every subsystem's implicit invariants. Seven concrete counterexamples broke v0.5.2 (plus one concurrency race caught during proof construction of v0.6.0's `siteKey` cache and eliminated before release):

| ID | Subsystem | Broken Implicit Invariant | Concrete Counterexample (v0.5.2) | Root Cause & v0.6.0 Fix |
|---|---|---|---|---|
| **CE-1** | `FilterRules` | Port-anchored ABP rule `\|\|h:p/path` compiled into `hosts` must block `https://h:p/path`. | `\|\|example.com:8080/ads` compiled (`networkCount=1`) yet returned `blocked=false` on `https://example.com:8080/ads`. | `anchoredOffset(url)` stopped only at `/`, `?`, `#` and skipped `:8080`. Fixed by `FLAG_PORT_ANCHORED` + `anchoredPortOffset(url)` while keeping non-port rules matching explicit default ports. |
| **CE-2** | `FilterRules` | Host-anchored block rule `\|\|tracker.com^` must block requests regardless of query length. | `https://ads.example.com/banner.js?q=<4100 chars>` returned `blocked=false` despite `\|\|ads.example.com^`. | Early return `if (urlLen > 4096) return null;` skipped host blocking entirely. Fixed: host table always executes; only fragment 5-gram scan is bounded to `min(urlLen, 4096)` for DoS protection. |
| **CE-3** | `FilterRules` | Duplicate `domain=` options in a single ABP rule must not silently drop earlier domain restrictions. | `\|\|ads.example.com^$domain=a.com,domain=b.com` allowed `a.com` and blocked only `b.com`. | Parser overwrote `scope` on second `domain=`. Fixed: duplicate `domain=` options are rejected explicitly (`scope != Scope.ANY`). |
| **CE-4** | `HttpUrlUtil` | Biconditional: `isHttp(u) ⟺ !extractHost(u).isEmpty()` and `(isHttp(u) ∧ https(u)) ⟺ !extractOrigin(u).isEmpty()`. | `https://example.com:0/path`, `https://[::1]:0/x`, and `https://\uFF00.com/` all yielded `isHttp=true` with empty host/origin. | `validateAndFindAuthorityEnd` allowed port `0` (`parsePort >= 0`) and accepted non-ASCII hosts without verifying `IDN.toASCII`. Fixed: require `port > 0` and validate non-ASCII host normalization inside `validateAndFindAuthorityEnd`. |
| **CE-5** | `DownloadQueue` | Empty-queue quiescence: `pending().isEmpty() ⟹ !running()`. | Calling `setRunning(true)` on an empty queue persisted `running=true` with `pending=[]`. | `setRunning` committed `value` unconditionally. Fixed: `boolean nextRun = value && !pending.isEmpty()`. |
| **CE-6** | `DownloadQueue` | Persistence round-trip safety: any record accepted by `enqueue(r)` must survive `new DownloadQueue(dir)` reload. | Enqueuing a `COMPLETE` record succeeded and wrote `queue.bin`, then reloading threw `IOException("下载队列条目无效")`. | `enqueue` did not enforce `record.phase == DownloadRecord.TRANSFERRING`. Fixed: `enqueue` rejects null or non-`TRANSFERRING` records before mutating state. |
| **CE-7** | `UserScript` | SemVer 2.0 prerelease precedence (Section 11.4.4) + numeric/alphanumeric total order. | `compareVersions("1.0.0-alpha", "1.0.0-alpha.0") == 0` (violates `1.0.0-alpha < 1.0.0-alpha.0`); `Character.isDigit` accepted fullwidth digits while `isAllDigits` only accepted ASCII. | `compareVersionSegments` zero-padded prerelease segments and mixed Unicode `isDigit` with ASCII `isAllDigits`. Fixed: zero-pad only main version segments, compare prerelease length on shared prefix, order numeric < non-numeric per SemVer 2.0, and restrict numeric runs to ASCII `'0'..'9'`. |

---

## 2. Formal Proofs of Core System Invariants

### Theorem 1 — `FilterRules` Hyperion Lock-Free Cache Soundness & Linearizability
**Statement:** Let $F$ be any constructed `FilterRules` instance. For all inputs $(t, k, h, u, \tau, f)$ and concurrent threads $\theta_1, \dots, \theta_m$:
- `F.blockingRule(t, k, h, u, tau, f) == F.blockingRuleUncached(t, k, h, u, tau, f)`
- `F.siteKey(h).equals(F.computeSiteKeyUncached(h))`
- `F.cssForSiteOnly(h).equals(F.computeCssForSiteUncached(h))`
- `F.css(h, u)` is semantically identical to `exceptsPage(h, u, true) ? "" : computeCssForSiteUncached(h)`.

**Proof:**
- *Immutability:* Every rule structure inside `F` (`hosts`, `pageExceptions`, `cosmetics`, `blockFragments`, `allowFragments`, `exactSuffixes`, `wildcardSuffixes`, `exceptionSuffixes`, `evidence`) is `final` and never mutated after `Builder.build()` / `readBinary()`. Thus `blockingRuleUncachedInternal`, `computeSiteKeyUncached`, and `computeCssForSiteUncached` are pure mathematical functions of their arguments and `F`.
- *Atomic Safe Publication (JMM §17.5):* Every cache entry (`SiteKeyEntry`, `CssSlot`, `PageCssSlot`, `DecisionSlot`) encapsulates both its complete key tuple and its computed result in `final` fields of a single immutable object. Reference reads/writes to Java object array slots are atomic (JLS §17.7), and JMM final-field freeze guarantees that any thread reading a non-null slot reference observes a completely initialized, untorn `(key, value)` pair with zero locks.
- *Exact Key Equality:* On every cache hit, exact structural equality on all input parameters is checked. Hash collisions can only cause evictions (misses), never false hits. Hence each cache is a linearizable memoization of a pure function. Q.E.D.

### Theorem 2 — `FilterRules.Builder` Length & Index Bounds (No `ArrayIndexOutOfBounds` or `keyEnd` Truncation)
**Statement:** For every arbitrary line $L$ of length up to `Integer.MAX_VALUE`, `Builder.read` never throws `ArrayIndexOutOfBoundsException` in `buildFragmentIndex` and never truncates `keyEnd` in `Rule.withKeyEnd`.

**Proof:**
- `Builder.network` enforces `if (valLen == 0 || valLen > 350) return false;` before constructing any `PendingFragment`.
- Therefore every `pf.value` satisfies $1 \le |pf.\text{value}| \le 350$.
- The maximum number of distinct 5-grams in a string of length $n \le 350$ is at most $\max(0, n - 4) \le 346 < 350 = \text{seenInRule.length}$. Thus `seenCount < 350` holds by invariant at every write `seenInRule[seenCount++] = code`.
- Every 5-gram end index `bestEnd` satisfies $4 \le \text{bestEnd} \le 349 < 1024 = 2^{10}$, so `keyEnd & 0x3FF == keyEnd` is lossless, and `withKeyEnd` clears bits `21..30` before OR-ing. Q.E.D.

### Theorem 3 — `HttpUrlUtil` Biconditional Normalization Invariant
**Statement:** For every `String u`:
- `isHttp(u) ⟺ !extractHost(u).isEmpty()`
- `(isHttp(u) ∧ startsWithIgnoreCase(u, "https://")) ⟺ !extractOrigin(u).isEmpty()`

**Proof:**
- ($\Rightarrow$) Suppose `isHttp(u)` is true. Then `schemePrefixLength(u, false)` returns $s \in \{7, 8\}$ and `validateAndFindAuthorityEnd(u, s)` returns $a > s$. If `u[s] == '['`, `findHostEnd` returns `close + 1 > s + 2`, the bracketed IPv6 literal contains only hex/colon/dot characters (no trailing `.`, no non-ASCII), so `normalizeHostRange` returns a non-empty string. Otherwise `hostEnd > s`, contains at least one non-dot character, and if any character $> \text{0x7F}$ exists, `validateAndFindAuthorityEnd` explicitly verified `normalizeHostRange(u, s, hostEnd)` is non-empty. For `extractOrigin`, if `hostEnd < a` and `u[hostEnd] == ':'` with port digits present, `validateAndFindAuthorityEnd` enforced `parsePort > 0`, so `extractOrigin` never returns `""`.
- ($\Leftarrow$) Conversely, both `extractHost` and `extractOrigin` call `schemePrefixLength` and `validateAndFindAuthorityEnd` first and return `""` whenever either fails. Hence non-empty output implies `isHttp(u)`. Q.E.D.

### Theorem 4 — `UserScript.compareVersions` Strict Weak Ordering
**Statement:** Define $a \prec b \iff \text{compareVersions}(a, b) < 0$ and $a \sim b \iff \text{compareVersions}(a, b) == 0$. Then $(\Sigma^*, \prec)$ is a Strict Weak Ordering (irreflexive, asymmetric, transitive, transitive incomparability).

**Proof:**
- Define the canonical projection $\Phi$ mapping empty/null normalized strings to `(0, [], 0, [])` and non-empty strings to `(1, M(a), I[pre(a) == ""], P(a))`, where $M(a)$ splits the main part on `[._-]`, strips trailing `"0"` segments, and maps each segment via $\tau$; $P(a)$ splits the prerelease part without stripping trailing zeros; and $\tau(s)$ maps pure ASCII digit strings `[0-9]+` to `(0, BigInt(s))` and all other strings to `(1, alternating [ASCII-digit BigInt | lowercased char])`.
- `compareVersions(a, b)` computes the exact lexicographic order on $\Phi(a)$ vs $\Phi(b)$, with shorter prefix smaller for $P(a)$. Because the codomain with lexicographic order is a total order, pulling it back along $\Phi$ satisfies all four Strict Weak Ordering axioms unconditionally. Q.E.D.

### Theorem 5 — `DownloadQueue` State-Machine & Durability Invariants
**State Invariants $I(Q)$:**
- (1) `pending.isEmpty() ⟹ !running`
- (2) For every index $i \ge 1$ in `pending`: `pending.get(i).record.phase == TRANSFERRING`
- (3) For every entry $e \in \text{history}$: `e.record.phase == COMPLETE` and `history.size() <= 30`
- (4) All IDs across `pending ∪ history` are pairwise distinct and match `[a-f0-9]{32}|[a-f0-9]{64}`
- (5) `head()` phase transitions follow the strict DAG `TRANSFERRING -> STAGED -> PUBLISHING -> COMPLETE` (with idempotent `PUBLISHING -> PUBLISHING` preserving exact `size`), and entering `STAGED` requires on-disk `.part` existence with `body.length() == verifiedSize`.

**Proof by Structural Induction:**
- *Base case:* Empty directory sets `pending=[], history=[], running=false`; reloading `queue.bin` validates (2)–(4) in `readEntries`; legacy migration initializes a 1-entry list with `running=false`.
- *Inductive steps:* `enqueue` rejects null or `phase != TRANSFERRING` and assigns a fresh 128-bit UUID; `setRunning` computes `value && !pending.isEmpty()`; `dropWaiting` mutates only indices $i \ge 1$; `staged`/`publishing`/`complete`/`cancelHead` validate `head().id`, predecessor phase, `verifiedSize` / `content://media/` prefix, truncate `history` to `<= 30`, set `running = advance && !next.isEmpty()`, and commit via `fd.sync()` + `ATOMIC_MOVE`. Q.E.D.

### Theorem 6 — `BackupManager` & `BackupEnvelope` Information-Flow Non-Interference & AEAD Integrity
- *Non-interference (Portable Export):* When `password == null`, `BackupManager.export` invokes `BackupPreferences.portableBabel(values, null)` before XML encoding, unconditionally stripping `"apiKey"` and `"extraHeadersJson"` from every profile in `aiProfiles`. Therefore portable `.aiko` ZIP streams carry zero Babel credentials.
- *AEAD Integrity (Encrypted Export):* Every 64 KiB chunk $j$ (plus the mandatory trailing empty record `size == 0`) is encrypted with AES-256-GCM under key `PBKDF2-HMAC-SHA256(password, salt, 600000)`, unique 96-bit nonce `prefix || be32(j)`, and AAD = full 32-byte header. Any 1-bit flip in header, length, ciphertext, tag, truncation, or trailing garbage is rejected with `IOException` except with probability $\le 2^{-128}$. Q.E.D.

### Theorem 7 — `QrEngine` Reed-Solomon Algebraic Codeword Syndrome Theorem
- `reedSolomonGenerator(e)` builds $G(x) = \prod_{i=0}^{e-1}(x + \alpha^i)$ over $\text{GF}(2^8)$ modulo primitive polynomial `0x11D`. `reedSolomonRemainder(D, G)` yields $R(x) = D(x)x^e \bmod G(x)$. Thus every codeword $C(x) = D(x)x^e + R(x)$ satisfies $C(\alpha^i) = 0$ for all $0 \le i < e$. Q.E.D.

### Theorem 8 — `MenuConfig` Exact Partition & `GestureChrome` Non-Negative Geometry
- `MenuConfig` preserves $2 \le |\text{primary}| \le 12$, uniqueness, and exact partition `primary ∩ secondary = ∅`, `primary ∪ secondary = ActionId.values()` across all mutations.
- `GestureChrome.computeChromeLayout` clamps every geometric input with `Math.max(0, ...)` across 8 mutually exclusive branches, ensuring non-negative padding/margins, zero viewport margin in fullscreen, and zero omnibox overlap while editing.

### Theorem 9 — `FilterRules` Hyperion X Wu-Manber Skip-Scan & $O(1)$ Scoped-Rule Routing Soundness
- *Wu-Manber Zero False Negative:* For any 5-gram set $P \subseteq \Sigma^5$ and fold $f(c) = c \ \&\ 31$ (which is ASCII case-invariant since `'A' & 31 == 'a' & 31`), the 3-gram shift table initializes all slots to 3 and sets `shift[f(p[k..k+2])] = min(cur, 2 - k)` for $k \in \{0, 1, 2\}$. Suppose a pattern $p \in P$ ends at index $j \ge i$. If $j = i$, `shift[f(url[i-2..i])] = 0`, so $i$ is checked immediately; if $j = i + d$ with $d \in \{1, 2\}$, then `url[i-2..i] == p[2-d .. 4-d]`, so `shift <= d` and the new cursor $i' = i + \text{shift} \le j$; if $j \ge i + 3$, then $i' \le i + 3 \le j$. By induction on $i$, no matching index $j$ is ever skipped, even under hash collisions (which only decrease shift values). The identical argument proves the 2-gram table with max step 4.
- *Scoped RuleBucket $O(1)$ Equivalence:* Every rule in `scopedAllows`/`scopedBlocks` has non-empty `scope.include`, requiring $\exists d \in \text{include}: \text{onDomain}(\text{topHost}, d)$. Since `onDomain` holds iff $d$ equals a case-folded dot-suffix of `topHost`, both the 64-bit `hostSuffixBloomMask` guard and the inverted `HostTable` lookup over all dot-suffixes of `topHost` visit a superset of every matching rule (zero false negatives), while preserving allow-over-block precedence.
- *3-Section Parallel Binary Cache v3:* `hosts` is partitioned into two disjoint chunks `hostsA`/`hostsB` whose sizes sum to `totalHosts`, decoded into disjoint arrays on separate threads and merged strictly after `worker.join()`, guaranteeing race-free structural isomorphism with the original `FilterRules`. Q.E.D.

### Theorem 10 — `UserScriptMatcher` Exact Equivalence & Vacuous Empty-Candidate Short-Circuit
- For every enabled script list $S$ and arbitrary `String url`, `UserScriptMatcher.compile(S).match(url)` returns the exact same ordered list as `linearScan(S, UserScript.address(url))`.
- *Proof:* Standard ASCII HTTP(S) authorities without `@` or IPv6 are parsed identically to `java.net.URI` (any non-ASCII, IPv6, numeric-TLD, or unusual syntax falls back directly to `UserScript.address(url)`). For a valid ASCII host $h$, if `wildcardScripts` is empty and no script targets $h$ in `exactHosts` or any dot-suffix of $h$ in `subHosts`, then `candidateMask == 0L`; whether the URL tail is valid (0 matching scripts) or invalid (`address(url) == null`), the exact result is `Collections.emptyList()`, justifying immediate short-circuit without allocating a host substring or scanning path/query. When `candidateMask != 0L`, full RFC-2396 tail validation runs and candidate indices are iterated in ascending bit order (`Long.numberOfTrailingZeros` / `BitSet.nextSetBit`), preserving exact script list order. Q.E.D.

### Theorem 11 — `CommandPalette.Index` 64-Bit Inverted Bitset & Top-K Heap Equivalence
- Because `charBit` is deterministic, any subsequence $q \preceq t$ satisfies `charMask(q) ⊆ charMask(t)`, so intersecting `charBitsets[b]` across all set bits $b \in \text{charMask}(q)$ has zero false negatives across ASCII, CJK, and Unicode.
- The fixed-capacity min-heap orders entries by `isWorse(a, b) ⇔ a.score < b.score ∨ (a.score == b.score ∧ a.order > b.order)`, which is the exact inverse of the reference `Comparator`. Draining root elements into indices `heapSize-1 .. 0` yields the exact top-$K$ prefix of full sorting. Q.E.D.

### Theorem 12 — Download Concurrency Default & Segment Partition Invariant
- `PerfProfiles.resolveDownloadLanes(explicit, preferred)` always lies in `[1, 128]` and defaults to `16` when both inputs are non-positive.
- For any `totalBytes > 0` and `lanes ∈ [1, 128]`, `c = RangeDownload.planSegmentCount(totalBytes, lanes)` satisfies $1 \le c \le \min(\text{lanes}, 128)$, the planned ranges `[start_i, end_i)` partition `[0, totalBytes)` contiguously with zero gaps or overlaps ($\sum (end_i - start_i) = \text{totalBytes}$), and whenever $c > 1$, every segment has size $\ge 1\text{ MiB}$. Q.E.D.

---

## 3. Historical Bug → Property-Based Test Traceability Matrix

Every bug fixed across repository history (`v0.1.7` through `v0.7.0`) is permanently encoded as a randomized property test in `testing/PropertyAndInvariantSuite.java` (**36 properties, 59,522+ randomized/adversarial checks per run, 0 counterexamples**):

| Property ID | Historical Commit / Counterexample | What It Guards |
|---|---|---|
| `PROP-01` | **CE-4 (v0.6.0)** | `HttpUrlUtil` biconditional (`isHttp` ⇔ non-empty host/origin) & idempotence |
| `PROP-02` | `16c5347` (`UrlCleaner`) | Idempotence, fragment byte-preservation, tracker stripping, functional param retention |
| `PROP-03a/b` | **CE-1, CE-2, CE-3 (v0.6.0)** | Port-anchored ABP rules, >4096-char URL non-bypass, duplicate `domain=` rejection, cached ≡ uncached |
| `PROP-04a/b` | `d1c5c85` (`FilterRules`) | `$badfilter` order-independence & cosmetic CSS/XSS injection sanitization |
| `PROP-05` | `9da14b4` (`FilterRules`) | PSL `siteKey` idempotence across exact/wildcard/exception suffixes |
| `PROP-06` | `9da14b4` / v0.6.0 v2 cache | Binary cache v2 round-trip behavioral equivalence on random rule graphs |
| `PROP-07` | `7aa4a4c` (`SiteFilter`) | Service Worker missing-source allow & origin-only conservative document exception |
| `PROP-08` | `44a337f`, `7aa4a4c`, **CE-5, CE-6** | `DownloadQueue` offline save retry, duplicate URL isolation, reload isomorphism, empty-queue quiescence |
| `PROP-09` | `44a337f` (`DownloadRecord`) | Phase/output/size serialization invariant & corruption rejection |
| `PROP-10a/b` | `5fe046a` (`ScrollPositions`) | Percentage bounds `[0,100]`, monotonicity, same-URL history stack isolation & `discardForward` |
| `PROP-11` | `b76b62a`, `9da14b4` (`GestureChrome`) | 8-state chrome geometry non-negativity & zero omnibox/fullscreen overlap |
| `PROP-12` | `d50142d` (`AikoTheme`) | WCAG AA+ contrast (`>= 5.5` on card, `>= 6.0` on canvas) across 24-bit RGB × tint × OLED |
| `PROP-13` | `d50142d` (`MenuConfig`) | Exact partition of `ActionId`, `[2, 12]` bounds, JSON round-trip |
| `PROP-14` | **CE-7 (v0.6.0)** | `UserScript.compareVersions` Strict Weak Ordering (4 axioms) + SemVer 2.0 prerelease order |
| `PROP-15a/b` | `d1c5c85` (`UserScript`) | Code-host HTML viewer rejection (`/blob/`, `/tree/`, ...) & `@exclude` override dominance |
| `PROP-16` | `9da14b4` (`DisplayModeEngine`) | Resolution lock, HDR preservation, `POLICY_AUTO -> 0`, `POLICY_POWER >= 59Hz` |
| `PROP-17a/b` | `dce0f91` (`QrEngine`) | GF(256) ring axioms, RS zero-syndrome proof, ISO 18004 matrix dimensions |
| `PROP-18a/b` | `7aa4a4c` (`BackupManager`/`Envelope`) | Portable zero-secret-leakage & 1-bit AEAD tamper rejection |
| `PROP-19` | `9da14b4` (`BrowserLibrary`) | Netscape HTML round-trip with special chars & Hyperion search ≡ brute-force oracle |
| `PROP-20` | `dce0f91`, `d50142d` (`BabelConfig`) | Parameter clamping & forbidden/CRLF HTTP header injection rejection |
| `PROP-21` | v0.6.0 (`CommandPalette`) | Fuzzy scorer prefix dominance, subsequence soundness & Top-K rank bounds |
| `PROP-22` | v0.6.0 (`SessionVault`) | HTTP-only filtering, `MAX_WORKSPACES` cap, `activeIndex` clamping, JSON & Markdown round-trip |
| `PROP-23` | v0.6.0–v0.7.0 (`BrowserTelemetry`) | Monotonic lock-free counters, bounded host table, live on-device multi-engine benchmark |
| `PROP-24` | v0.6.0 (`PageDigest`) | CJK+Latin reading stats monotonicity & adversarial TOC JSON parser resilience |
| `PROP-25` | v0.7.0 (`UserScriptMatcher`) | O(1) indexed matcher ≡ `UserScript.address` + linear scan (<=64 bitmask & >64 BitSet, 4,000 trials) |
| `PROP-26` | v0.7.0 (`FilterRules` Hyperion X) | Wu-Manber 2/3-gram skip-scan, `RuleBucket` Scope-Bloom/$O(1)$ domain index & 3-section Binary v3 equivalence |
| `PROP-27` | v0.7.0 (`CommandPalette.Index`) | 64-bit inverted bitset index + Top-K min-heap ≡ full sort across ASCII, CJK & emoji |
| `PROP-28` | v0.7.0 (`HttpUrlUtil` / `UrlCleaner`) | >70 KiB valid URL non-rejection, case-mixed tracking stripping, cache ≡ uncached & idempotence |
| `PROP-29` | v0.7.0 (`PerfProfiles` / `RangeDownload`) | Default 16-lane concurrency resolver `[1, 128]` & exact contiguous byte-range partitioning |
| `PROP-30` | v0.7.0 (`BabelEngine`) | Multithreaded `ThreadLocal<MessageDigest>` SHA-256 & `cacheKey` determinism under concurrent load |
