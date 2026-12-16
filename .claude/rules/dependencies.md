---
paths:
  - "pom.xml"
  - "trip/pom.xml"
  - "jsft/pom.xml"
---

# Stack and dependency pins

Java 25 · Jakarta EE 10 (Servlet 6.1, Faces 4.1 / Mojarra, CDI 4.1 / Weld) · PrimeFaces 15 + extensions (`jakarta`
classifier) · Jersey 3.1 (REST) · MapStruct · Lombok · Jackson · AWS SDK v2, sync clients blocking on virtual threads
(DynamoDB, SES, Secrets Manager, CloudWatch Logs, S3, CloudFront, CodePipeline, STS for page translation's
identity token; every SDK artifact excludes
`netty-nio-client` AND `apache5-client`, so the one sync `apache-client` makes client discovery unambiguous and the only
Netty in the WAR is Lettuce's) · Lettuce (**must stay 6.x** -- the build pins Netty 4.1; Lettuce 7 needs Netty 4.2) ·
BCrypt (`at.favre.lib`) · PayPal server SDK · Stripe Java SDK (blocking HttpURLConnection; the key travels per call in
`RequestOptions`, never the global `Stripe.apiKey`) · Anthropic Java SDK (`com.anthropic:anthropic-java`, the page
translation engine only, `translate/ClaudeTranslator`; its OkHttp already ships through PayPal) · Apache POI · SLF4J
with Log4j 2 as its backend (`log4j-slf4j2-impl` + `log4j-core`, Apache-2.0; config `log4j2.xml`; it replaced logback,
EPL-2.0 / LGPL-2.1, on 2026-11-29) · TestNG · NightMonkeys `imageio-heif` (chat-photo HEIC decode over the SYSTEM
libheif via FFM -- needs `--enable-native-access` plus an unversioned `libheif.so` on `java.library.path`; without it
HEIC uploads get a clean "convert to JPEG" rejection and everything else works) · metadata-extractor (EXIF orientation)
· OWASP Java HTML Sanitizer (Apache-2.0 or BSD-2-Clause, no runtime dependencies; parses and writes hand-authored page
HTML for `content/PageHtml`, `docs/migrations/html-clean.md`; keep it current, its 2026 releases are bypass fixes) ·
jsoup (MIT, no runtime dependencies; the HTML5 parser behind `content/HtmlCheck`, which validates HTML stored and shown
as written; moving the cleaners onto it and dropping OWASP is medjugorje#180) · ICU4J (Unicode License v3, MIT-style, no
runtime dependencies; plural-aware message formatting for `i18n/MessageText`, since the JDK's `MessageFormat` cannot
express Croatian's three plural forms, `docs/i18n.md`) · Micrometer `micrometer-core` 1.18 (Apache-2.0, with
`micrometer-commons`, `micrometer-observation` and `jspecify`, Apache-2.0, and `HdrHistogram`, CC0 or BSD-2-Clause; the
meters and JVM binders behind the app's own metrics, published by our own `ValkeyMeterRegistry`, `docs/metrics.md`;
owner-approved 2026-11-24).

**License rule (owner, 2026-11-29): no copyleft in what the product SHIPS.** The WAR, the iOS app and the Android
app are sold, so:

- Strong or network copyleft (GPL without the Classpath Exception, AGPL, SSPL, EUPL, OSL) never ships, anywhere.
- The two apps ship no copyleft at all (their own checks: `UniteTrip/scripts/lint.sh`, `UniteTripAndroid`'s
  `check`).
- The WAR ships weak copyleft (LGPL, EPL, MPL, CDDL, GPL with the Classpath Exception) only for an UNMODIFIED
  library the owner approved, listed with its reason in `trip/src/test/resources/policy/war-weak-copyleft.txt`
  (today the Jakarta Faces, REST and annotation stack, two javax jars the PayPal SDK needs, and jsft, our public
  fork). A POM often lists the licenses of code it bundles, not a choice, so a copyleft entry counts whatever else
  is listed, unless `war-dual-licensed.txt` records that the library really is offered under a choice and the
  permissive option is taken (today only Javassist).
- `ShippedLicensesTest` enforces it on every build, reading the license plugin's list of runtime dependencies
  (`target/generated-sources/license/THIRD-PARTY.txt`, also shipped as the WAR's attribution notice); the pages
  repo's `VendoredLicensePolicyIT` does the same for the browser libraries it vendors. A license nobody has
  classified fails until someone reads it: a new license or a new weak-copyleft library is the owner's decision.
- Build and test tools may be copyleft: they run unmodified and never reach an artifact. Today: checkstyle
  (LGPL-2.1), JaCoCo (EPL-2.0), SpotBugs (engine LGPL-2.1; its Maven plugin Apache-2.0) with Find Security Bugs
  (LGPL-3.0), the license-maven-plugin (LGPL-3.0), and PMD (below).

PMD (`pmd-java` 7.30, BSD-style) is build-only too: a TEST-scoped dependency, run unmodified by `DuplicationTest` for
its copy-paste detector (CPD), never on the application classpath or in the WAR (added 2026-11-29). It brings
Saxon-HE (MPL-2.0), pcollections (MIT), checker-qual (MIT) and ASM (BSD), all test scope. It is declared LAST in
`trip/pom.xml` so none of its transitive versions can win over one the WAR ships; after bumping it, diff
`mvn -pl trip dependency:list -DincludeScope=runtime` before and after.

`--enable-preview` (for `StructuredTaskScope`) is set in the compiler args, the surefire argLine, the container's
`CATALINA_OPTS` AND `../medjugorje/ci/buildspec-integtest.yml`; see `.claude/rules/threading.md`.

- `trip/pom.xml`'s `annotationProcessorPaths` REPLACES the parent's: Lombok is re-listed there, and
  `lombok-mapstruct-binding` must sit between Lombok and `mapstruct-processor`, or the mappers generate empty.
- A `--` inside an XML comment makes a POM unparseable (it is easy to type when writing "--" for a dash); the
  xhtml `--` guard does not cover pom files.
