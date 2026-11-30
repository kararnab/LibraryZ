# LibraryZ — Rebuild Plan

## Vision

A LibraryZ-equivalent: crowdsourced book/document metadata, file storage
(pdf/epub/mobi/etc.), and per-user personal libraries (shelves, progress,
ratings).

## Repo audit (from the abandoned state)

### Reusable as-is (light cleanup only)

- `pkg/utils/jwt.go` — JWT issue/verify + bcrypt helpers.
- `pkg/db/db.go` — GORM + Postgres init with pool tuning.
- `pkg/config/config.go` — env-var config pattern.
- `pkg/utils/errorcodes.go` — `AppError` wrapper pattern.
- `internal/auth/` — signup/login works end-to-end. Add an email-unique error
  path and an `/auth/verify` endpoint for in-process middleware.
- `internal/gateway/middleware.go` — Bearer-token middleware.
- `cicd/k8s/` — namespace + Deployment/Service patterns. Ports need fixing.

### Reusable as a *pattern* only — rewrite the substance

- `internal/catalog/` — `Book{ID, Title, Author, Genre, Keywords}` is too thin.
  No file blobs, no editions, no ISBN/OpenLibrary IDs, no contributors.
  `Keywords []string` won't migrate cleanly in GORM. Keep the
  handler/service/repo shape; replace the model.
- `internal/recommendation/` — toy in-memory collaborative + content-based
  filters with no persistence. Park; revisit when real interaction data exists.

### Throw away

- `internal/catalog/service.gox` — abandoned gRPC stub.
- `internal/gateway/handler.go` — hand-coded per-route proxies; not needed in a
  monolith.
- `cicd/Dockerfiles/catalog/Dockerfile` — bug: builds `/auth-service`, runs
  `/catalog-service`. Replace with one multi-stage Dockerfile.
- `api/` protos — incomplete and unused; delete unless we commit to gRPC.

### Missing for the vision

File blobs, editions vs. works, contributor identity on edits, moderation /
approval, full-text search, personal library (`user_books`, shelves, progress),
tags.

## Architecture decision: modular monolith first

Cut scope hard. One Go binary, packages by domain (`internal/auth`,
`internal/catalog`, `internal/storage`, ...). The microservice + gateway +
gRPC split was premature and is most of what's broken. We can split later if a
service genuinely needs independent scaling.

## Phased plan

### Phase 1 — foundation (DONE)

1. Collapse `cmd/*` into one `cmd/libraryz/main.go`. ✓
2. Replace `Book` with `Work` / `Edition` / `Tag` + `work_tags` join. ✓
3. GORM auto-migrations on startup. ✓
4. `internal/storage` interface + `Local` impl (content-addressed by sha256,
   sharded by first 2 hex chars, dedup at write time). ✓
5. JWT middleware moved to `internal/middleware`, injects `user_id` into
   request context. ✓
6. Router extracted to `internal/server.New(Deps)` so `cmd/libraryz` and
   tests share wiring. ✓

### Phase 1.5 — contract + smoke tests (DONE)

7. Hand-written OpenAPI 3.1 spec at `openapi/libraryz.yaml`. ✓
8. Go integration tests in `internal/server/smoke_test.go` — full happy path
   (signup → login → create work → upload edition → dedup re-upload →
   download + sha header) and an auth-required check on writes. ✓
9. Unit tests in `internal/storage/local_test.go` — round-trip, dedup,
   exists/delete. ✓
10. Tests use in-memory SQLite via `glebarez/sqlite` (pure Go, no Docker, no
    CGO). Production stays on Postgres.

### Phase 1.75 — KMP/CMP frontend visuals (DONE)

11. Compose Multiplatform app under `frontend/`, targets:
    Android + Desktop (JVM) + Web (Wasm/JS) build on Linux/macOS; iOS
    targets declared, framework-link on macOS only. ✓
12. All 5 wireframe screens implemented to the design bundle's
    `LibraryZ Wireframes.html`: AuthGate, Browse (populated + empty),
    WorkDetail, Upload (bottom sheet on compact, dialog on expanded),
    PdfPreview. ✓
13. M3 light + dark schemes match `tokens.jsx` verbatim. ✓
14. Adaptive: compact = phone single-pane; expanded (≥840dp) = navigation
    rail + list-detail (matches the desktop wireframe). ✓
15. Mock data + stub click handlers + snackbar host. No HTTP, no real file
    picker, no PDF rendering yet — those are Phase 1.76. ✓
16. Verified end-to-end on Linux: `:composeApp:assembleDebug` (APK),
    `:composeApp:desktopJar`, `:composeApp:compileKotlinWasmJs` all green.
    iOS auto-disabled with `kotlin.native.ignoreDisabledTargets=true`. ✓

### Phase 1.76 — frontend goes live (IN PROGRESS)

**Auth slice (DONE 2026-05-26)**

16a. Ktor 3 client + kotlinx-serialization wired across all four targets
     (CIO on JVM/Android, ktor-client-js on Wasm, Darwin on iOS). ✓
16b. `ApiClient.signUp()` / `login()` hit the real `/auth/*` endpoints;
     `AuthState` holds the JWT in memory. ✓
16c. Permissive `corsForDev` middleware on the Go backend so browsers
     (wasm) and any non-same-origin client work. Wraps the router so
     OPTIONS preflights answer 204 before mux's method matcher 405s. ✓
16d. Android: `INTERNET` permission + `network_security_config.xml`
     allowing cleartext to `10.0.2.2` (emulator), `localhost`/`127.0.0.1`,
     and `192.168.29.234` (dev machine LAN IP for real-device testing). ✓
16e. `AuthGateScreen` shows inline error mapping (401/5xx/network)
     and a loading spinner on the primary button. ✓

**Works + persistent JWT slice (DONE 2026-05-26)**

17. **WorksRepository / `WorksState`** — `ApiClient.listWorks()` /
    `getWork()` with snake_case `JsonNamingStrategy`; Browse + WorkDetail
    consume `WorksState` which exposes loading / error / list tri-state.
    `MockData` no longer referenced from `App.kt`. Backend's ListWorks now
    preloads `Editions` so the per-row chip shows real counts. ✓
18. **Persistent JWT** — `TokenStore` expect + four actuals:
    - Android: file under `Context.filesDir` (no DataStore dep). Context
      threaded via `AndroidContextHolder` set in `MainActivity`. ✓
    - Desktop: `${user.home}/.libraryz/token`. ✓
    - Wasm: `window.localStorage`. ✓
    - iOS: `NSUserDefaults` (Keychain when we tighten security). ✓
    `AuthState.bootstrap()` runs from a `LaunchedEffect`, fills the in-memory
    session, and a second `LaunchedEffect` jumps the nav to Browse if a
    token was restored. Logout clears both memory and store. ✓
19. **ApiClient** now takes a `tokenProvider: () -> String?` so authenticated
    endpoints can call `.maybeAuth()` without each call site knowing about
    `AuthState`. ✓

**Upload slice (DONE 2026-05-26)**

20. **FilePicker** expect + four actuals:
    - Android: `ActivityResultContracts.OpenDocument` via
      `rememberLauncherForActivityResult` + `ContentResolver` read. ✓
    - Desktop: `java.awt.FileDialog` from a background coroutine. ✓
    - Wasm + iOS: `isFilePickerSupported = false`; call site shows a
      NYI snackbar. ✓
21. **Upload endpoints on `ApiClient`** — `createWork(CreateWorkRequest)`
    and `uploadEdition(workId, format, language, fileName, bytes)`
    (multipart). Both authenticated via `maybeAuth()`. ✓
22. **`UploadSheet` refactored** around a sealed `UploadSubmission`
    (`NewWork` vs `AddEdition`). Form state stays inside the sheet;
    caller passes a single `suspend (UploadSubmission) -> Unit`. Real
    progress indicator (indeterminate). Button disabled until a file is
    picked + title is non-empty (NewWork). ✓
23. **Format inference** — for the NewWork flow, format is inferred from
    the picked file extension via `inferFormatFromName()` (pdf/epub/mobi/
    azw3/djvu/cbz/txt → uppercase; else fallback PDF). ✓
24. **App.kt wires it up** — on success: `nav.pop()` + `works.refresh()`
    (NewWork) or `works.refreshOne(workId)` (AddEdition).

**Preview + download slice (DONE 2026-05-26)**

25. **Download edition** — `ApiClient.downloadEdition(id): ByteArray`
    against the public `GET /editions/{id}/download`. ✓
26. **Save to disk** — `expect val isDownloadSupported`, `expect suspend
    fun saveDownload(name, bytes): String`. Android writes to
    `getExternalFilesDir(DIRECTORY_DOWNLOADS)/<name>` (no permission
    needed), Desktop writes to `~/Downloads/<name>`. Wasm + iOS NYI
    (snackbar at call site). Filename = `${sanitizeFilename(work.title)}
    .${edition.format.lowercase()}`. ✓
27. **PDF rendering** — `expect class PdfBackend(bytes)` with
    `pageCount` + `suspend renderPage(pageIndex, widthPx): ImageBitmap`
    + `close()`. Android uses `PdfRenderer` + `ParcelFileDescriptor` over
    a temp file in `cacheDir`; Desktop uses Apache PDFBox 3.0.3 with
    `PDFRenderer.renderImageWithDPI`, BufferedImage → PNG bytes → Skia
    `Image` → `toComposeImageBitmap()`. Wasm + iOS stubs with
    `isPdfPreviewSupported = false`. ✓
28. **`PdfPreviewScreen` rewritten** — fetches bytes via `ApiClient` in a
    `LaunchedEffect`, constructs `PdfBackend`, renders the current page
    sized to the available width, prev/next chevrons in the top app bar
    with `enabled` gating, `DisposableEffect` closes the backend on
    teardown. ✓
29. **`App.kt` hoisted handlers** — `previewEdition` checks
    `isPdfPreviewSupported`; `downloadEdition` checks
    `isDownloadSupported` and snackbars the saved path on success. Both
    are now shared between the compact `WorkDetailScreen` and the
    expanded `ListDetailLayout` paths. ✓

**Tests slice (DONE 2026-05-26)**

30. **Frontend tests** — `commonTest` source set with `kotlin.test`,
    `kotlinx-coroutines-test`, and `ktor-client-mock`. ✓
    - Refactored `TokenStore` from `expect class` to an interface +
      `FileTokenStore`/`LocalStorageTokenStore`/`UserDefaultsTokenStore`
      named implementations so `commonTest` can use a `FakeTokenStore`.
    - `AuthState.signIn` / `clear` made suspend (dropped the internal
      `CoroutineScope`); `App.kt` wraps logout in `scope.launch`.
    - `ApiClient` accepts an optional `HttpClientEngine` so tests can
      inject `MockEngine`.
    - `ApiClientTest` (11 tests): signup happy + 4xx error, login bearer
      extraction + missing-header + 401 paths, list/get works decoding +
      paging params, createWork bearer auth, uploadEdition multipart
      content-type, downloadEdition exact-byte round-trip, 500 → ApiException.
    - `AuthStateTest` (5 tests): bootstrap with/without saved token,
      bootstrap idempotency, signIn persists + updates session, clear
      wipes memory + store.
    - `WorksStateTest` (5 tests): initial loading tri-state, refresh
      success/error, refreshOne replaces in place, find returns
      cached/null.
31. **Backend tests** added in `internal/server/smoke_test.go`:
    - `TestCORSPreflight` — OPTIONS returns 204 with Allow-Origin echoed,
      regression net for the "wrap whole router" trick that lets us
      intercept preflights before mux's method matcher 405s.
    - `TestCORSExposesAuthorizationOnRealRequest` — checks
      Access-Control-Expose-Headers includes `Authorization` so the
      browser can read the JWT cross-origin.
32. **Result: 21/21 frontend + 7/7 backend tests passing.** ✓

**Wasm parity slice (DONE 2026-05-26)**

33a. **`Picker.wasmJs.kt`** — `<input type="file">` appended hidden to
     the DOM, programmatically clicked, FileReader reads selected file as
     `ArrayBuffer` → `Int8Array` → `ByteArray`. `isFilePickerSupported`
     flipped to `true`. ✓
33b. **`Download.wasmJs.kt`** — `Int8Array` copied from `ByteArray`,
     passed across the `@JsFun` boundary into a small JS snippet that
     wraps it in a `Blob`, calls `URL.createObjectURL`, synthesizes an
     `<a download>` click, then revokes the URL.
     `isDownloadSupported` flipped to `true`. ✓
33c. **Two compile errors caught on first build, fixed:**
     `File.size` in Wasm interop is `JsNumber` (not `Double`) → went via
     `toDouble().toLong()`. `ByteArray` can't be a `@JsFun` parameter
     type → use `Int8Array` (an external type) instead, copy bytes
     once before the call. ✓
33d. Verified by `./gradlew :composeApp:wasmJsBrowserDevelopmentRun`
     on `http://localhost:8081/` against the Postgres-backed Go
     backend over CORS. ✓

**Wasm PDF preview slice (DONE 2026-05-26)**

34. **Wasm PDF preview via pdf.js**. Refactored `PdfBackend` from `expect
    class (bytes)` to an interface + `expect suspend fun openPdf(bytes):
    PdfBackend` factory — needed because pdf.js is fully async (returns
    Promises). Android/Desktop wrap their sync construction in trivial
    suspend factories. ✓
    - `index.html` loads pdf.js v3.11.174 UMD (last version that exposes
      `window.pdfjsLib` globally; v4 is ESM-only and harder to wire from
      `@JsFun`).
    - `Pdf.wasmJs.kt` uses three `@JsFun` bridges (`pdfJsOpen`,
      `pdfJsPageCount`, `pdfJsRenderPage`) and `Promise.await()` from
      `kotlinx.coroutines`. Render path: pdf.js → canvas →
      `canvas.toBlob('image/png')` → `Int8Array` → `ByteArray` →
      `Skia.Image.makeFromEncoded` → `toComposeImageBitmap()`.
    - `PdfPreviewScreen` updated to construct the backend in a
      `LaunchedEffect` (instead of `remember`) because the factory is
      suspend; error path captured in `loadError`.
    - **Gotcha (build)**: Kotlin/Wasm dev compile OOM'd at 2g heap once
      pdf.js / Skiko / coroutines all came together. Bumped
      `kotlin.daemon.jvmargs=-Xmx4g` in `gradle.properties`.
    - **Gotcha (interop, important)**: `kotlin.js.Promise<JsAny?>.await()`
      in Kotlin/Wasm 2.0.21 silently collapses the resolved value to
      `null` — verified by logging `id=1` on the JS side and observing
      `null` on the Kotlin side. The fix is to **skip `await()` entirely
      and bridge via a Kotlin callback**: `@JsFun` external takes a
      `(...)->Unit` resolve callback, JS invokes it when its Promise
      settles, Kotlin wraps that in `suspendCancellableCoroutine`. See
      the `awaitHandle` / `awaitBytes` helpers in `Pdf.wasmJs.kt` and
      the comment above `openPdf`. Don't ever replace those with
      `.await()` — pages will silently stay blank.
    - Compounded with that: pdf.js's `PDFDocumentProxy` stays on the JS
      side in a global registry keyed by an Int id; only the id crosses
      back into Kotlin. Keeps the boundary surface to ints + Int8Array.

**Still pending in this phase**

35. **iOS implementations** — **drafted 2026-05-27, pending macOS verification.**
    The three `iosMain` actuals are now written (no longer NYI stubs):
    - File picker → `UIDocumentPickerViewController` + a
      `UIDocumentPickerDelegateProtocol` delegate, security-scoped read into a
      `PickedFile` (`Picker.ios.kt`).
    - Download → writes to the app's Documents dir via `writeToFile`
      (`Download.ios.kt`); share-sheet flow is the follow-up.
    - PDF preview → `PDFKit.PDFDocument` + `PDFPage.thumbnailOfSize`, then
      UIImage→PNG→Skia `Image`→`ImageBitmap`, mirroring the Desktop/Wasm final
      hop (`Pdf.ios.kt`). Shared `NSData`↔`ByteArray` bridges in `IosData.kt`.
    All `isXSupported` flags flipped to `true`. **Not compiled on this Linux
    host** — `compileIosMainKotlinMetadata` is SKIPPED when the Native targets
    are disabled, so these are type-checked only on a Mac (`compileKotlinIos*`
    / a Xcode run). Likely touch-ups there: exact Kotlin/Native binding names
    (`NSData.create(contentsOfURL=)`, `PDFDocument(data=)` nullability,
    `thumbnailOfSize(forBox=)`), the deprecated `windows.first` root-VC lookup,
    and Info.plist keys for Files-app visibility.

**Resume checkpoint**

Android + Desktop + Wasm v0 are fully functional. iOS device-capability
actuals (picker / download / PDF) are drafted (2026-05-27) but unverified
until a macOS build. **Next is Phase 2 — crowdsourcing.**

### Phase 2 — crowdsourcing (DONE)

The short version:

6. `Contribution` table: proposed edits to `Work` metadata. Fields:
   `status` (pending/approved/rejected), `contributor_id`, `patch (jsonb)`,
   `reviewer_id`, `decided_at`. Approve atomically applies the patch.
7. Moderator role flag (`is_moderator`) on `User`. Middleware gates
   `/contributions/{id}/approve|reject`. `GET /auth/me` exposes the flag
   to the frontend.
8. Full-text search via Postgres `tsvector` on `Work`
   title/authors/description. SQLite tests use a `LIKE` fallback via a
   driver-aware service method; Postgres-only tsvector tests are
   `//go:build postgres` tagged. Defer OpenSearch.

Slicing: 2.1 contribution backend → 2.2 moderator role → 2.3 search →
2.4 contributions UI → 2.5 moderator queue UI → 2.6 search UI. Per-slice
outcomes are logged below.

**Slice 2.1 — Contribution backend (DONE 2026-05-27)**

36. `internal/contribution/` package added (`repository.go`,
    `service.go`, `handler.go`). `Contribution` model uses
    `gorm.io/datatypes.JSON` for the `Patch` column — picks `JSONB` on
    Postgres and TEXT on sqlite automatically, no explicit type tag.
    Brought in `gorm.io/datatypes v1.2.7`; transitively upgraded
    `gorm.io/gorm` from 1.25.12 → 1.30.0. Existing tests still pass. ✓
37. **Endpoints wired** in `internal/server/server.go`:
    - Public: `GET /contributions[?status=&limit=&offset=]`, `GET /contributions/{id}`.
    - Authed: `POST /works/{id}/contributions`, `POST /contributions/{id}/approve`,
      `POST /contributions/{id}/reject`, `GET /me/contributions`.
    - Approve/Reject use plain `Auth` for now; the moderator gate lands in slice 2.2. ✓
38. **Open-question decisions taken** (recorded here so 2.2/2.6 don't re-ask):
    - **Patch shape:** flat partial object, e.g. `{"patch": {"title":"...","authors":"..."}}`. Whitelist enforced on Approve, not on submit, so the original proposal stays auditable. Allowed keys: `title`, `subtitle`, `authors`, `description`, `language`, `publication_year`, `isbn`, `openlibrary_id`.
    - **Moderator promotion:** psql/SQL only in v0 (see slice 2.2 wiring). No admin endpoint.
    - **Search ranking:** `created_at DESC` on both dialects in v0; `ts_rank` deferred.
    - **Self-view:** `/me/contributions` (authed) instead of `?contributor=me` on the public list — cleaner auth boundary. Supports optional `?status=`.
39. **Approve is transactional** (`s.db.Transaction(...)`): re-reads the contribution, refuses if not pending (returns `ErrAlreadyDecided` → 409), filters patch through `allowedPatchFields`, applies via `tx.Table("works").Updates(map[string]any{...})` (no `internal/catalog` import — keeps the package dependency-light), then marks `status=approved, reviewer_id, decided_at`. ✓
40. **Tests** (13 new, all passing):
    - `internal/contribution/service_test.go` — 8 unit tests covering submit / list-by-status / list-by-contributor / empty-patch / unknown-work / approve-applies-whitelist-and-drops-rest / reject / double-approve / approve-after-reject (all errors return `ErrAlreadyDecided`).
    - `internal/server/smoke_test.go` — 5 HTTP smoke tests: submit+list, approve-updates-work, reject-does-not, double-approve→409, invalid-patch-fields-ignored.
    - Backend total: **20 tests** (was 7). ✓
41. **OpenAPI** spec extended with the six new endpoints + `Contribution` and `SubmitContributionRequest` schemas + a `contributions` tag. ✓

**Slice 2.2 — Moderator role (DONE 2026-05-27)**

42. **`User.IsModerator bool`** added to `internal/auth/repository.go` with `json:"-"`. The `json:"-"` is deliberate — without it, a SignUp request body could pass `"is_moderator": true` and self-promote, because `SignUp` decodes directly into `User`. The Me handler defines its own `MeResponse` to expose the flag on output. ✓
43. **`internal/middleware.Moderator(*gorm.DB)`** added. Must run after `Auth` (reads `user_id` from context). Queries the `users` table via `tx.Table("users").Select("is_moderator")` rather than importing `internal/auth` — keeps the middleware package dependency-free of any domain package. Returns 401 if no user in ctx, 403 if user not found or `!is_moderator`. ✓
44. **Routes restructured** in `internal/server/server.go`:
    - `/auth/me` (GET) added to the existing `authed` subrouter.
    - A new `mod := authed.NewRoute().Subrouter()` with `Use(middleware.Moderator(d.DB))` now hosts `/contributions/{id}/{approve,reject}`. gorilla/mux composes ancestor middleware automatically, so a request matches Auth → Moderator → handler. ✓
45. **Moderator promotion is out-of-band by design (no admin endpoint in v0).** Run against the live DB:
    ```sql
    UPDATE users SET is_moderator = true WHERE email = 'you@example.com';
    ```
    On sqlite (dev/tests), the same `UPDATE` works. Admin UI lands in a later phase.
46. **Frontend wiring**:
    - `User` model added to `commonMain/.../data/Models.kt` (`id: Long`, `email`, `name`, `isModerator: Boolean`).
    - `ApiClient.me(): User` calls `GET /auth/me` with bearer auth.
    - `AuthState` gains a `user: User?` `mutableStateOf` plus an `isModerator` convenience accessor.
    - Construction is circular (ApiClient needs `auth.token`, AuthState wants `api.me()`), broken via a `setUserFetcher(fetch: suspend () -> User?)` post-hoc setter. App.kt wires it in the `remember { ApiClient(...).also { client -> auth.setUserFetcher { runCatching { client.me() }.getOrNull() } } }` block.
    - Fetcher failures are swallowed inside AuthState so an offline cold-start with a stale token keeps the session and just leaves `user = null` until a later refresh succeeds. ✓
47. **Tests**:
    - Backend smoke tests added: `TestModeratorRequiredForApprove`, `TestModeratorRequiredForReject`, `TestAuthMeReturnsCurrentUser`, `TestAuthMeRequiresAuth`. The four existing approve/reject smoke tests were updated to promote their test user via a new `promoteModerator(t, db, email)` helper. `newTestServer(t)` now returns `(*httptest.Server, *gorm.DB)` so tests can mutate state directly. Backend total: **24** (was 20). ✓
    - Frontend tests added: ApiClientTest gains `meAttachesBearerAndDecodesIsModerator` and `meOn401ThrowsApiException`. AuthStateTest gains 5 cases covering user population on bootstrap (with/without saved token), fetcher-failure tolerance, signIn populate, and clear wipes user. Frontend total: **28** (was 21). ✓
48. **OpenAPI** spec extended: `/auth/me` (authed) + `Me` schema. ✓

**Slice 2.3 — Full-text search (DONE 2026-05-27)**

49. **`catalog.Service.SearchWorks(ctx, q, limit, offset)`** is driver-aware via `s.db.Dialector.Name()`:
    - **Postgres path:** `WHERE search_vector @@ plainto_tsquery('simple', ?)` against a GIN-indexed `tsvector` column maintained by a BEFORE INSERT/UPDATE trigger over `title || ' ' || authors || ' ' || description`. Uses the `simple` text-search config (no stemming / no stopwords) so exact words match how users expect.
    - **sqlite fallback:** `LOWER(title) LIKE ? OR LOWER(authors) LIKE ? OR LOWER(description) LIKE ?` with a `%`-wrapped, lowercased pattern. Works on both dialects but only used on sqlite. Empty `q` short-circuits to `[]Work{}` in the service; the handler 400s before reaching the service. ✓
50. **Postgres-only migration** lives in `internal/catalog/search.go` as `migratePostgresSearchExtras(db)`, called from `catalog.Migrate` after `AutoMigrate`. No-op on non-Postgres dialects. Idempotent (uses `ADD COLUMN IF NOT EXISTS`, `CREATE OR REPLACE FUNCTION`, `DROP TRIGGER IF EXISTS` + recreate, and a one-time backfill `UPDATE` for rows inserted before the trigger existed). ✓
51. **Route** wired in `internal/server/server.go` as `GET /works/search` (public). **Registered before `/works/{id}`** so mux matches the `search` segment literally instead of capturing it into `{id}` and then 400'ing on a bad UUID. ✓
52. **Tests:**
    - **sqlite smoke** (`internal/server/smoke_test.go`): `TestSearchWorksMatchesTitleAuthorsDescription` (case-insensitive matches across all three columns), `TestSearchWorksEmptyQueryReturns400`, `TestSearchWorksNoMatchReturnsEmptyArray`, `TestSearchWorksOrderedByCreatedAtDesc`. Includes a new `createWorkFull(...)` and a `searchTitles(...)` helper that URL-escapes the query. Backend total now **28** (was 24). ✓
    - **Postgres-only tsvector verification** (`internal/catalog/search_postgres_test.go`, `//go:build postgres`): three tests covering title match, author + description match, and trigger-fires-on-UPDATE. Skips when `DATABASE_URL` is unset; otherwise drops + remigrates the catalog tables, so **do not point `DATABASE_URL` at production**. Run with:
      ```bash
      DATABASE_URL='postgres://user:pass@localhost:5432/libraryz?sslmode=disable' \
        go test -tags=postgres ./internal/catalog/...
      ```
53. **OpenAPI** spec extended: `/works/search` (public, required `q`, optional `limit`/`offset`, 400 on empty). ✓
54. **Frontend impact: none in this slice.** Search UI lands in 2.6.

**Slices 2.4 + 2.5 + 2.6 — Phase 2 frontend (DONE 2026-05-27)**

Implemented in one bundled pass off a Claude Design handoff
(`https://api.anthropic.com/v1/design/h/17bXcvj-5hoxulUlYWSmYA`). The
handoff resolved the open design questions: edited-field marker = primary
tint + 6dp leading dot (NOT side-by-side diff); rail icon = `rate_review`;
badge shown only when count > 0, capped at `99+`, error color; **no new
tokens** — reuses `primary` with alpha for edited / diff tints, and
existing `error` for the badge.

55. **Slice 2.4 — EditWorkSheet**:
    - `data/Contribution` model and `data/api/SubmitContributionRequest` (patch as `Map<String, JsonElement>` so `publication_year` rides as int while strings stay strings). `ApiClient.submitContribution(workId, patch)`.
    - `ui/screens/EditWorkSheet.kt` mirrors UploadSheet's host pattern (ModalBottomSheet compact / AlertDialog expanded). 8 editable fields with per-field dirty tracking via a `mutableStateMapOf`; submit button disables until ≥1 field differs from prefill or `publication_year` is non-parseable. Edited treatment: primary border + `primary @ 8%` container + primary label color + 6dp dot in label + " · edited" suffix. ISBN + OpenLibrary ID render Roboto Mono. Description is the only multiline field; expanded layout uses a two-column grid with description spanning both.
    - `Screen.EditWork(workId)` added to nav. WorkDetail's top-app-bar overflow gets a "Suggest edit" item (real `DropdownMenu` replacing the old no-op icon). On submit: snackbar "Edit submitted for review." then `nav.pop()`.
    - +1 ApiClientTest (`submitContributionPostsPatchWithBearerAndDecodesResponse`) verifies bearer auth, `{"patch":{…}}` wrapper, and int-typed `publication_year` on the wire. ✓

56. **Slice 2.5 — ContributionQueueScreen + moderator nav entry**:
    - **Backend tweak**: `Contribution.ContributorName string \`gorm:"-" json:"contributor_name,omitempty"\`` field; `service.populateContributorNames(ctx, cs)` batch-loads the users referenced by a result set (one query for the whole batch via `WHERE id IN ?`) and sets the field in place. Called from `List`, `Get`, and the `Approve`/`Reject` transactional paths. Failure swallowed best-effort — UI falls back to "user #ID". +1 unit test (`TestListPopulatesContributorName`).
    - `ApiClient.listContributions(status)`, `.approveContribution(id)`, `.rejectContribution(id)`.
    - `data/api/ContributionsState.kt` — tri-state shape parallel to `WorksState`; `approve` / `reject` mutate the list locally on success so the moderator keeps their place in the queue.
    - `ui/screens/ContributionQueueScreen.kt` — top app bar with `N pending` primary-tint chip and a refresh button. Body adapts to compact (LazyColumn) vs expanded (LazyVerticalGrid Fixed(2)). Each `ContribCard` shows the contributor avatar (2-letter initials in a `secondaryContainer`-tinted circle), name + short timestamp, divider, and per-field diff lines (field name in Roboto Mono, value on a `primary @ 12%` chip). **Diff caveat**: the backend's `patch` only stores the proposed new values; rendering "old strikethrough → new" the way the design does would need either a backend join on the target Work or a client-side resolve. For v0 we render `→ new on tinted chip`. Approve + Reject open M3 `AlertDialog`s for confirmation; Reject is destructive (error-tint text button). Four states wired: list / loading (skeleton-ish placeholders with `CircularProgressIndicator`) / empty ("All caught up" + check icon) / error (retry button).
    - **Nav rail Review entry** in `App.kt`'s `NavRail`, gated on `auth.isModerator`. Uses `Icons.Outlined.RateReview` + a `BadgedBox` with the pending count (errored badge, `99+` cap). `Screen.ContributionQueue` added.
    - **Compact overflow** on Browse: `DropdownMenuItem` "Review" with leading icon + trailing `Badge` showing the count; gated on `auth.isModerator`.
    - +4 ApiClientTest cases (`listContributionsForwardsStatusFilter`, approve / reject, approve-403) + new `ContributionsStateTest` (5 cases). ✓

57. **Slice 2.6 — Browse search**:
    - `ApiClient.searchWorks(q, limit, offset)`. `WorksState` gains `searchQuery: String?`, `isSearching`, `search(q)` (blank query falls back to `refresh()`), and `refresh()` now clears `searchQuery` so the highlight state stays consistent.
    - `BrowseScreen` top app bar toggles into a custom `SearchAppBar` (back arrow + pill-shaped TextField with leading search icon, placeholder copy, and a trailing × clear button). 300ms debounce via `LaunchedEffect(queryText)` so the network only fires after the user stops typing.
    - `WorkCard.title` accepts a `highlight: String?` and renders via a new `highlightMatches(...)` helper that builds an `AnnotatedString` with `SpanStyle(background = primary @ 20%)` around each case-insensitive match.
    - `EmptyState` now takes an optional `icon` parameter. Browse's no-results state passes `Icons.Outlined.Search` (visually distinct from the "empty library" book icon) plus the "Try a different title, author, or ISBN." copy.
    - Result-count strip ("N results") rendered above the list when a search is active.
    - +2 ApiClientTest cases (search happy + 400) + 3 WorksStateTest cases (search populates `searchQuery`, blank query falls back to refresh, refresh clears the search query). ✓

**Test totals after the bundled pass:**
- Backend: **29 tests** (was 28; +1 for `populateContributorNames`).
- Frontend: **43 tests** (was 28; +6 ApiClientTest cases, +5 ContributionsStateTest, +3 WorksStateTest, +1 from the existing AuthStateTest refactor — no net loss). All four target compiles green (Android + Desktop + Wasm; iOS still all-stub on Linux). ✓

**Design vs implementation gaps to flag for follow-up:**
- **Relative timestamps** in the queue cards (e.g. "12 min ago") would need `kotlinx-datetime` as a new dep. Punted to a follow-up — for now cards show `YYYY-MM-DD HH:MM` extracted from the ISO `created_at`.
- **Tappable work title** in queue cards is wired (calls `onOpenWork(workId)`) but visual affordance is minimal — proper hover/press states are a polish pass.
- **My contributions** view (submitter's history) is intentionally out of scope per the design brief; the backend endpoint (`GET /me/contributions`) is already live from slice 2.1.

**Diff "old → new" — DONE 2026-05-27 (closed the gap above before Phase 3):**

58. **Contribution responses now carry `current`** — a `map[string]any` (`gorm:"-" json:"current,omitempty"`) holding the target Work's present value for each field named in `patch`. Populated by `service.populateCurrentValues` via one batched `WHERE id IN (…)` query over the works table (mirrors `populateContributorNames`); both run from a shared `enrich(ctx, cs)` helper called by `List` / `Get` / `Approve` / `Reject`. Resolved at read time, so it reflects the Work as it stands now.
59. **Latent slice-2.1 bug fixed along the way**: `allowedPatchFields` and the Approve `Updates` used the patch key `openlibrary_id`, but GORM names the `OpenLibraryID` column **`open_library_id`** — so approving any contribution touching that field would have errored on a non-existent column (never caught because no test approved it). `allowedPatchFields` is now a `map[string]string` (wire-key → DB-column); Approve translates before the UPDATE. Regression test `TestApproveOpenLibraryIDMapsToColumn` added. Also a `TestListPopulatesCurrentValuesFromWork` unit test. Backend now **31 tests**.
60. **Frontend** `Contribution` gains `current: Map<String, JsonElement>`; `DiffLine` renders `old (strikethrough) → new (tinted chip)` in a `FlowRow` so long values wrap. `(empty)` fallback for unset olds (incl. `publication_year == 0`); `(cleared)` for an explicit null new. `ContributionsStateTest` payload carries `current` and asserts it decodes. OpenAPI `Contribution` schema documents `current`.

Next: **Phase 3 — personal library** (`UserBook`: shelves, status, progress, rating, notes).

### Phase 3 — personal library

9. `UserBook` — `user_id`, `work_id`, shelf, status (want/reading/read),
   progress (page or %), rating, notes, timestamps.

**Slice 3.1 — `UserBook` backend (DONE 2026-05-27)**

61. `internal/library/` package added (`repository.go`, `service.go`,
    `handler.go`, `service_test.go`), modeled on `internal/contribution/`.
    `UserBook` has a composite `uniqueIndex:idx_user_work` over
    `(user_id, work_id)` — one entry per user per work, and the upsert key.
    Fields: `status` enum (`want`/`reading`/`read`) **plus** a free-form
    `shelf` string; `current_page` + `total_pages` + `progress_percent`;
    `rating *int` (pointer so "unrated" ≠ 0 and an upsert can clear it);
    `notes`; `started_at`/`finished_at`; timestamps. ✓
62. **Read-time enrichment**: each row carries an embedded `Work *catalog.Work`
    (`gorm:"-"`), filled by `service.enrich` via one batched
    `WHERE id IN (?)` + `Preload("Editions")`. **This is the one deliberate
    cross-package import** — `internal/library` imports `internal/catalog` for
    the `Work` type (acyclic; catalog never imports library). Contribution had
    avoided importing catalog for decoupling; library *composes* works, so the
    embed is the right call and spares the My Library screen a second
    round-trip. ✓
63. **`Upsert` is a partial patch** — `UpsertRequest` uses pointer fields, so a
    PUT only changes the fields it sends (set status without clobbering a
    rating, etc.). On first touch the entry defaults to `want`. Validates
    status ∈ enum, rating ∈ 1..5, percent ∈ 0..100 (`ErrInvalid*` → 400).
    Status transitions auto-stamp `started_at` (→ `reading`) and `finished_at`
    (→ `read`, which also forces `progress_percent = 100` unless a percent is
    sent the same request); stamps are idempotent. ✓
64. **Endpoints** on the existing `authed` subrouter (all per-user, none
    moderator-gated), `{id}` = work id: `GET /me/library[?status=&shelf=]`,
    `GET/PUT/DELETE /me/library/{id}`. `library.Migrate` added to
    `server.Migrate`. ✓
65. **Tests**: `service_test.go` (10 unit funcs — create/partial-update/
    unknown-work/invalid-inputs [5 subtests]/reading-stamps-started/
    read-stamps-finished+forces-100/explicit-percent-kept/list-by-status+shelf/
    get-404/delete+delete-missing) and 5 HTTP smoke tests in
    `internal/server/smoke_test.go` (PUT-requires-auth/PUT→GET-embeds-work/
    list-status-filter/delete→404/invalid-status-400). Backend total: **46**
    top-level funcs (was 31). OpenAPI extended with the four
    `/me/library*` paths + `UserBook` and `UpsertLibraryEntryRequest` schemas +
    a `library` tag. ✓

**Slices 3.2 + 3.3 — Phase 3 frontend (DONE 2026-05-27)**

66. **Data + API**: `data/UserBook` (+ `LibraryStatus` constants) with an
    embedded `work: Work?`. `ApiClient` gains `listLibrary`, `getLibraryEntry`
    (**404 → null**, the "not in library" signal), `upsertLibraryEntry` (PUT;
    `UpsertLibraryRequest` is nullable-field so `encodeDefaults=false` drops
    unset fields on the wire — partial patch), `removeFromLibrary` (DELETE). ✓
67. **`data/api/LibraryState.kt`** — tri-state list parallel to
    `ContributionsState`, plus a per-work `cache` (a present null value = "looked
    up, not in library", distinct from absent). `upsert`/`remove` keep cache +
    list in sync; `mergeIntoList` drops an entry that no longer matches an active
    status filter. `refresh(status?)` remembers the filter. ✓
68. **WorkDetail controls** (`WorkDetailScreen.kt`) — a "My Library" card shown
    when signed in: three status `FilterChip`s, a 5-star rating row, a progress
    `Slider` (shown while `reading`), and debounced (600ms) shelf + notes
    fields. Handlers hoisted in `App.kt` (`libraryUpsert`/`libraryRemove`) and
    shared by the compact + expanded (`ListDetailLayout`) paths; the entry is
    loaded in the same `LaunchedEffect` that refreshes the work. ✓
69. **My Library screen** (`LibraryScreen.kt`) — modeled on
    `ContributionQueueScreen`: status filter chips (All/Want/Reading/Read),
    compact `LazyColumn` vs expanded `LazyVerticalGrid(Fixed(2))`, cards using
    the embedded work for title/authors with a status badge, rating stars, and a
    `LinearProgressIndicator` while reading. Four states (list/loading/empty/
    error). `Screen.Library` added to nav; a nav-rail "My Library" entry
    (`Icons.Outlined.Bookmarks`, gated on signed-in) sits next to Browse/Review,
    and a compact Browse-overflow "My Library" item mirrors it. The rail's old
    "Library" entry was relabeled **"Browse"** to disambiguate from the new
    personal library. ✓
70. **Tests**: +5 `ApiClientTest` (404→null, decode+embedded-work, PUT partial-
    patch+bearer, list status filter, DELETE) and a new `LibraryStateTest`
    (7 cases: refresh+cache, filter forwarding, 500 error, loadEntry-404→null,
    upsert merge, filter-drop on status change, remove clears). Frontend total:
    **55** (was 43). All three host targets compile green (Android + Desktop +
    Wasm; iOS still all-stub on Linux). ✓

**Design vs implementation notes (carried forward):**
- `total_pages` has no server-side source yet (we don't parse PDFs for page
  counts on the backend); it's a user-entered number in v0. The PdfBackend's
  `pageCount` could prefill it client-side in a later polish pass.
- `progress_percent` and `current_page` are stored independently (no
  server-side reconciliation); the UI drives whichever the user edits. The
  WorkDetail control currently exposes the percent slider only.

### Phase 4 — discovery

10. Revisit `internal/recommendation` once `UserBook` ratings exist.

> **Note:** the naive v0 below was superseded by the Phase 5 matrix-factorization
> model. The v0 content+popularity logic is *retained in code* as the cold-start
> fallback (see Phase 5), not deleted.

**Slice 4.1 — recommendation backend (DONE 2026-05-27)**

71. `internal/recommendation/` package added (`service.go`, `handler.go`,
    `service_test.go`). **No model, no migration** — it only *reads*
    `works`/`work_tags`/`tags`/`user_books`. Imports `internal/catalog` for the
    `Work` type (acyclic, same as `library`); reads `user_books` via a raw
    `Table("user_books")` query to stay decoupled from `internal/library`. ✓
72. **Naive content + popularity algorithm** in `Recommend(userID, limit)`:
    load the user's library → `seen` (excluded) + liked `seeds` (rating ≥ 4 or
    status reading/read), rating-weighted; build a taste profile of author
    tokens (semicolon-split, lowercased) + tag ids from seed works; score a
    capped (500) pool of unseen works by overlap × weight in Go; rank by score
    → popularity → recency; **fall back to globally popular works** (most
    library-adds) for cold start / short result sets, tagged
    `"Popular on LibraryZ"`. Returns `[]Recommendation{ work, reason, score }`.
    The O(pool) in-Go scan is the deliberate v0 simplification (SQL/precompute
    is the "improve later" path). ✓
73. **Endpoint** `GET /me/recommendations[?limit=]` on the existing `authed`
    subrouter; no `Migrate` change. ✓
74. **Tests**: `service_test.go` (4 unit — content pick excludes seen, higher
    rating outranks, cold-start popularity, short-set popular fill) + 2 server
    smoke tests (auth-required, content-match returns sibling + reason + never
    re-recommends a library item). Backend total: **52** top-level funcs
    (was 46). OpenAPI extended: `/me/recommendations` + `Recommendation` schema
    + `recommendations` tag. ✓

**Slice 4.2 — "For You" frontend (DONE 2026-05-27)**

75. **Data + API + state**: `data/Recommendation(work, reason?, score?)`;
    `ApiClient.recommendations(limit)`; `data/api/RecommendationsState.kt`
    (tri-state, parallel to `ContributionsState`). ✓
76. **`ui/screens/ForYouScreen.kt`** — modeled on `LibraryScreen`: top app bar
    "For You" + refresh, compact `LazyColumn` / expanded
    `LazyVerticalGrid(Fixed(2))`, each item the shared `WorkCard` with the
    `reason` as a primary-tint caption; tap → `WorkDetail`. Four states
    (list/loading/empty["Nothing to recommend yet" + `AutoAwesome`]/error). ✓
77. **Nav**: `Screen.ForYou`; routed in `App.kt` (compact + expanded, same
    shape as `Screen.Library`, `recs.refresh()` on entry). Nav-rail "For You"
    entry (`Icons.Outlined.AutoAwesome`, gated on signed-in) next to My Library;
    compact Browse-overflow "For You" item (`BrowseScreen` gained an
    `onForYouClick`). ✓
78. **Tests**: +2 `ApiClientTest` (bearer + decode work/reason, 401) + new
    `RecommendationsStateTest` (refresh success / 500 error). Frontend total:
    **59** (was 55). All three host targets compile green. ✓

**Non-goals (v0, the "improve later" surface):** no new deps/tables/precompute;
authors matched as lowercased semicolon tokens (no alias/fuzzy); no dismiss
feedback loop, diversity, or recency decay — pure overlap + popularity.

### Phase 5 — recommendation v1: matrix factorization (DONE 2026-05-27)

Upgrades the v0 recommender to a trained latent-factor model, served from
precomputed tables, with diversity / explanations / dismiss feedback / an
offline eval gate. New dep: **`gonum.org/v1/gonum/mat`** (the `go` directive
moved 1.23 → 1.24, gonum's minimum).

**Slice 5.1 — MF trainer + tables.**
79. `internal/recommendation/model.go` — four GORM tables (`rec_work_factors`,
    `rec_user_factors`, `rec_work_neighbors`, `rec_dismissals`); vectors stored
    as `datatypes.JSON` (`[]float64`) for Postgres/sqlite parity (no pgvector).
    `recommendation.Migrate` added to `server.Migrate`. ✓
80. `trainer.go` — **implicit ALS** (Hu–Koren–Volinsky): `p_ui=1` if interacted,
    confidence `c_ui = 1 + α·trainWeight` (every library add counts; rating/status
    sets strength). Per-iteration `YᵀY`/`XᵀX` precompute + per-row gonum Cholesky
    solve (`SolveVec`). Builds top-N item-item cosine neighbors. **Atomic swap**:
    all tables rewritten in one transaction so readers never see a half-trained
    model. `Config{Factors=32, Iterations=15, Lambda=10, Alpha=40, Seed=42}`. ✓
    (Lambda was 0.1 until 2026-10-08: too weak against α=40 confidences, so
    the model memorized each user's row and the eval gate passed only by
    luck on ~half of holdout draws.)
81. Tests: clustering (intra-cluster work-vector cosine > cross; a cluster user
    scores its cluster's works higher) + empty-corpus clears tables. ✓

**Slice 5.2 — serving rewrite.**
82. `Recommend` now: MF primary (`userVec·workVec` over unseen works) **with the
    v0 content+popularity scorer retained as the cold-start fallback** when the
    user has no trained vector — so we never regress below v0. ✓
83. **Diversity cap** (`applyDiversityCap`): ≤2 results per primary author / first
    tag, with a second uncapped pass so we never return fewer than possible. ✓
84. **Richer explanations**: "Because you liked <Title>" (nearest liked work by
    in-memory cosine, threshold 0.1) / "Readers like you also added this" /
    "Popular on LibraryZ" (fallback/fill). ✓
85. **In-process training** wired in `cmd/libraryz/main.go`: non-blocking train
    on startup + `time.Ticker` (`LIBRARYZ_REC_RETRAIN_INTERVAL`, default 6h);
    `pkg/config` gained `RecRetrainInterval`/`RecFactors`/`RecAlpha`. ✓
86. Smoke test: seed two clusters of works + synthetic co-users, `Train`
    synchronously, then `GET /me/recommendations` returns the unseen cluster-mate
    ranked above out-of-cluster works; the pre-train fallback test still passes. ✓

**Slice 5.3 — dismiss / feedback.**
87. `rec_dismissals` + `POST /me/recommendations/{id}/dismiss` (idempotent via
    `ON CONFLICT DO NOTHING`); `Recommend` folds dismissals into the exclude set.
    Frontend: `ApiClient.dismissRecommendation`, `RecommendationsState.dismiss`
    (removes locally), a "Not interested" button per For You card. Smoke test +
    +1 ApiClientTest + +1 RecommendationsStateTest. ✓
    Undo (2026-10-10): `DELETE /me/recommendations/{id}/dismiss` (idempotent)
    + `RecommendationsState.undismiss` (restores the card at its position),
    wired to an "Undo" action on the "Removed from For You" snackbar. ✓

**Slice 5.4 — offline eval harness.**
88. `eval.go` (`Evaluate`: leave-N-out holdout → precision/recall/hit-rate@K, MF
    vs popularity baseline) + `eval_test.go` (`//go:build eval`), run via
    `go test -tags=eval ./internal/recommendation/...`. On a 4-cluster /
    disjoint-taste synthetic set it asserts **MF hit@10 > popularity hit@10**
    (observed 0.719 vs 0.688). Excluded from default `go test` (CI stays fast). ✓

**Totals after Phase 5:** backend **56** top-level test funcs (57 with
`-tags=eval`); frontend **61**. All host targets compile green.

**Non-goals / caveats (v1):** MF needs interaction volume to shine — the v0
fallback covers cold users/items and the eval harness is the gate (if MF doesn't
beat popularity on real data, tune k/α/λ/iterations). In-process training only
(no `cmd/rectrain` CLI / external scheduler yet); recs reflect the last retrain;
no time decay / negative sampling beyond dismissals.

### Phase 6 — operational hardening (DONE 2026-10-11)

Prepares the backend to run as **stateless instances behind a load balancer**.
Nothing here changes product behavior; it's about not falling over under
concurrency, abuse, or a second replica.

**Topology (2026-05-28):**
- **Now:** single node (one machine) — current `docker-compose.yml`.
- **Target to start HA:** **2 app instances** behind an LB. ⚠️ On a *single
  node* this gives rolling-deploy + process-crash resilience only — the machine
  (and the one Postgres / MinIO / Redis on it) is still a SPOF. It is **not**
  machine-level HA. True HA needs the stateful tier replicated across nodes
  (below).
- **Future:** may span **multiple nodes**. The app is already stateless (JWT
  auth, blobs in object storage, no session affinity), so scaling out is mostly
  a deploy/wiring change; the stateful deps are what need real addresses and
  replication when crossing nodes — Postgres (primary + standby / managed HA),
  MinIO (distributed mode, see Storage section), Redis. Storage is already
  abstracted behind the `Storage` interface (production = S3/MinIO, selected
  by `LIBRARYZ_S3_ENDPOINT`), so that leg is a config change.

Decision recap: edge rate limiting via **Kong** (preferred over hand-rolled Go
middleware); connection pooling via **pgbouncer** once the per-instance pools
outgrow Postgres's connection budget. Note: an *edge* gateway in front of the
monolith is **not** the banned internal microservice gateway
(`internal/gateway`, gRPC fan-out) — that prohibition still stands.

**Slice 6.1 — in-app server hardening (DONE 2026-05-28).**
89. `cmd/libraryz/main.go` now builds an explicit `http.Server` with
    `ReadHeaderTimeout` (10s, the primary Slowloris defense), `ReadTimeout` (30s),
    `WriteTimeout` (60s), `IdleTimeout` (120s) — all env-tunable
    (`LIBRARYZ_{READ_HEADER,READ,WRITE,IDLE}_TIMEOUT`) — and drains on
    SIGINT/SIGTERM via `signal.NotifyContext` + `srv.Shutdown` (budget
    `LIBRARYZ_SHUTDOWN_TIMEOUT`, 20s) so LB rolling deploys don't sever live
    conns. **Download/upload caveat resolved:** the streaming handlers clear
    their per-request deadline via `http.NewResponseController` (download →
    `SetWriteDeadline`, upload → `SetReadDeadline`), so the global timeouts guard
    normal requests without truncating ≤500 MiB transfers. ✓
90. DB pool right-sized: `pkg/db/db.go` `InitDB` now takes a `PoolConfig`
    (`MaxOpenConns` default **25**, `MaxIdleConns` default 10 clamped ≤ open,
    `ConnMaxLifetime` 1h), all env-driven (`LIBRARYZ_DB_MAX_OPEN_CONNS`,
    `LIBRARYZ_DB_MAX_IDLE_CONNS`, `LIBRARYZ_DB_CONN_MAX_LIFETIME`). Fixes the
    latent `MaxOpenConns=100` vs Postgres `max_connections=100` collision —
    2 instances × 25 = 50 < 100 fits with headroom. ✓

**Slice 6.2 — Kong edge gateway (rate limiting, DONE 2026-05-28).**
91. Kong added to `docker-compose.yml` (`kong:3.9.1`, DB-less, declarative
    config at `deploy/kong/kong.yml`). The `libraryz` container is no longer
    published on the host; host `:8080` now maps to Kong's proxy port 8000, so
    the frontend's existing base URL keeps working with zero client changes.
    `redis:7-alpine` added as the shared rate-limit counter store
    (`policy: redis` on every rate-limiting plugin — `local` would let an
    attacker multiply their allowance by the replica count). `request-size-limiting`
    plugin enabled: service-wide 5 MB ceiling, upload route bumped to 550 MB so
    `LIBRARYZ_MAX_UPLOAD_BYTES` (500 MiB ≈ 524 MB) remains the precise
    enforcer and Kong is the outer coarse guard. `KONG_NGINX_HTTP_CLIENT_MAX_BODY_SIZE=600m`
    so nginx doesn't 413 before the plugin runs. TLS termination is documented
    as a prod-only step on Kong (HTTP only in dev compose). ✓
92. Per-route rate limits (per-IP), shipped:

    | Route                                   | Limit                  |
    |-----------------------------------------|------------------------|
    | `POST /auth/login` (regex)              | 5/min, 30/hr           |
    | `POST /auth/signup` (regex)             | 3/min, 10/hr           |
    | `POST /works/{id}/editions` (regex)     | 30/hr (was 10, see 93) |
    | everything else (service-level fallback)| 60/min                 |

    Upload route also sets `request_buffering: false`; download route sets
    `response_buffering: false` so multi-hundred-MB transfers stream through
    Kong instead of being spooled. ✓
93. **Per-user limits: chose option (a) — per-IP, no app change.** Decision
    recorded so we don't relitigate it: option (b) duplicates the HS256 JWT
    secret into Kong (extra rotation surface for marginal benefit at this
    scale), and (c) reintroduces a per-instance in-app limiter that the whole
    point of moving to Kong was to avoid. Revisit (b) iff per-user
    granularity is actually needed (e.g. a single IP fronting many legitimate
    users gets rate-limited as a group). Reminder: behind a real LB in prod,
    configure Kong's `trusted_ips` + `real_ip_header=X-Forwarded-For` so
    `limit_by: ip` keys on the client, not the LB. ✓

    **Revisited 2026-10-10 for uploads only.** Per-IP turned out to be the
    wrong unit for the upload limit: it counted rejected attempts
    (duplicates, failed checks, cancels), capped NAT'd users as a group, used
    clock-hour windows, and measured requests rather than the bytes and
    review load that actually need protecting. Uploads now have a
    per-account quota in the app (`catalog.UploadQuota`): successful
    editions per user over a rolling window, files **and** bytes, tiered
    (new/unverified accounts smaller, moderators exempt), checked before the
    body is read and again at insert under a user-row lock. This is neither
    (b) nor (c): it's **DB-backed**, so every replica sees the same counts
    (the objection to (c) was per-instance state). Kong's per-IP upload
    limit stays as a flood guard, raised to 30/hr. Every other route keeps
    option (a).

**Slice 6.3 — pgbouncer (connection pooling, DONE 2026-05-28).**
> **Shipped early** (vs. the original "wait until the connection budget gets
> tight" plan) so the auth + prepared-statement decisions land once, in the same
> change as the wiring. The multiplexing benefit is latent at one instance —
> 25 client conns × 1 instance fits the 100 Postgres budget trivially — but the
> operational shape (DSN, pool sizes, depends_on chain) is now what production
> will use as instance count grows.
94. pgbouncer added between `libraryz` and `postgres` in `docker-compose.yml`
    (`edoburu/pgbouncer:v1.23.1-p3`, **transaction** pool mode, `DEFAULT_POOL_SIZE=25`,
    `MAX_CLIENT_CONN=100`, `AUTH_TYPE=plain` — cleartext on the compose network,
    pgbouncer does scram-sha-256 upstream to Postgres). `libraryz` `DATABASE_URL`
    repointed to `pgbouncer:6432`. Host port 5432 stays exposed on the `postgres`
    service so direct access (psql, `go test -tags=postgres`, ad-hoc migrations)
    bypasses pgbouncer — transaction-mode pooling is surprising for DDL/schema
    work, so don't route it through pgbouncer. ✓
95. **`PrepareStmt` resolution: chose option (a) — disable.** `pkg/db/db.go`
    now omits `PrepareStmt` from `gorm.Config{}` (defaults to false), and the
    libraryz DSN sets `default_query_exec_mode=exec` so pgx's own per-connection
    statement cache is also off. Both are required: GORM's flag controls
    *app-side* caching, pgx's mode controls *driver-side* caching, and either
    one alone still produces `prepared statement "..." does not exist` under
    transaction pooling. Why (a) over (b)/(c): session pooling would defeat
    most of pgbouncer's point; pgx protocol-level caching has the same
    transaction-mode failure mode and would just move the workaround into the
    driver config. Perf cost is negligible at this workload — queries are
    simple indexed lookups dominated by network RTT and bcrypt, not by query
    planning. Reminder for future schema work: `go test -tags=postgres` and
    direct `psql`/migration sessions connect to Postgres on 5432, not
    pgbouncer on 6432. ✓

**Slice 6.4 — the 2-instance cutover (DONE 2026-10-11).** The deploy change
the slices above set up, plus what testing it under load turned up:
- compose runs `libraryz-1` and `libraryz-2` from one `x-libraryz` template
  (one image), and Kong's upstream has both as targets, with passive health
  checks (connection failures, timeouts, gateway 5xx; app 500s don't eject),
  `retries: 3` on connection errors and a 2s connect timeout.
- **Draining**: on SIGTERM `/ready` answers 503 `draining` for
  `LIBRARYZ_DRAIN_DELAY` (compose 15s, default 0) while the instance keeps
  serving, then `Shutdown` as before. `stop_grace_period: 45s`, since
  Docker's default 10s would SIGKILL mid-drain.
- `restart: unless-stopped`: a crashed instance comes back (checked with a
  Go SIGQUIT exit: healthy again in ~7s). There was no restart policy.
- `scripts/rolling-deploy.sh`: one instance at a time, waiting for Docker
  *and Kong* to report it healthy (Kong's admin API through `resty`; the
  image has no curl).
- Measured under ~25 req/s through Kong, a quarter authenticated writes: 0 of
  3,728 requests failed across a rolling deploy, 0 of 1,044 across a SIGKILL.
  A control run with no drain also lost none at this load (Kong retries
  refused connections and requests are short), so the drain is kept for
  long requests and the keep-alive race, not for anything this test showed.

**Sequencing.** All three slices landed in Phase 6 on 2026-05-28, ahead of the
2-instance HA cutover, so the operational shape is locked in once and the
cutover is a pure deploy change. 6.1 fixed a real bug + Slowloris (timeouts +
graceful drain + right-sized pool). 6.3 (pgbouncer + PrepareStmt/exec-mode
resolution) landed even though one instance fits Postgres trivially — better
to bake the DSN and cache decisions in now than during an incident. 6.2 (Kong
+ Redis) followed so the rate-limit + body-size posture is identical at one
instance and at N — the only thing the second instance changes is whether the
Redis counters matter, and they're already wired.

**Non-goals (Phase 6):** no Kubernetes manifests (the `cicd/k8s/` patterns from
the audit stay parked until there's a cluster), no autoscaling policy, no
service mesh, no read replicas (single primary is fine at this scale), no
Redis use beyond Kong's rate-limit store.

### Phase 7 — correctness, safety, and v0.1.0 readiness (DONE 2026-10-11)

Came out of an audit of the code after Phase 6. Most of the items are bugs
found during the audit and confirmed with throwaway tests. The rest close
gaps that matter before tagging `v0.1.0` and before the 2-instance HA cutover.
Every item has a GitHub issue. Two security findings are **tracked privately**
per [SECURITY.md](SECURITY.md) (no public issue); they're listed here as S1/S2
without details. Baseline: `752c7b0`, `go vet` + `go test ./...` green.

**Slice 7.1 — security + data integrity (DONE 2026-10-04).**
96. **S1** — security hardening of work creation (tracked privately). Fix
    lands with a regression test in `internal/server/smoke_test.go`. ✓
97. **Duplicate edition upload → 409** ([#2](https://github.com/kararnab/LibraryZ/issues/2)).
    **Decision (2026-10-04): reject, don't share.** Identical bytes already
    stored as *any* edition return `409 Conflict`, naming the existing edition
    and work. This replaces the Phase 1 "Dedup → yes, return the existing
    edition" behaviour (see Decisions below), which handed back another work's
    edition on a cross-work upload. A concurrent duplicate that loses the race
    on the unique index also maps to 409, not 500. **Found while
    implementing:** pdfcpu stamps the current time and a time-based file ID
    into every PDF it writes, so the sanitized bytes of the same PDF never
    hash the same twice. PDF dedup had never worked: each re-upload stored
    a new blob and a new edition. Fix: hash the upload *before*
    sanitization into a new `editions.source_sha256` column (unique,
    nullable; rows from before the column existed stay NULL, which is fine
    under the pre-alpha data policy below), and match a duplicate on either
    hash. pdfcpu has no option to
    make its output deterministic. Known gap: the NewWork upload flow creates
    the work before uploading, so a 409 there leaves an empty work behind;
    cleanup is part of #13. ✓
98. **`storage.Local` key validation** ([#3](https://github.com/kararnab/LibraryZ/issues/3)).
    Keys must be 64-char lowercase hex. On a bad key, return `ErrInvalidKey`
    instead of panicking in `path()`. Apply the same check in `S3`. ✓

**Slice 7.2 — correctness.**
99. **Atomic contribution decisions** ([#4](https://github.com/kararnab/LibraryZ/issues/4)).
    Use a conditional `UPDATE … WHERE status='pending'` and check
    `RowsAffected`, so two moderators deciding at once can't double-apply.
    Needs a Postgres-tagged concurrency test, because sqlite serializes writers. ✓
100. **Validate contribution patches at submit** ([#5](https://github.com/kararnab/LibraryZ/issues/5)).
     Reject unknown keys, wrong types, an empty title, and over-long strings
     with 400. The stored patch stays verbatim (for auditing), and approve
     keeps its whitelist filter as defense-in-depth. ✓
101. **Frontend clears expired sessions** ([#6](https://github.com/kararnab/LibraryZ/issues/6)).
     A central 401 handler in `ApiClient` calls `auth.clear()` and sends the
     user back to AuthGate (`/auth/login` excluded). Landed together with #15:
     on 401 the client first tries one serialized refresh, and only clears the
     session (with a "session expired" snackbar) if that's rejected. ✓
102. **Browse pagination** ([#7](https://github.com/kararnab/LibraryZ/issues/7)).
     Infinite scroll for list and search. Today only the newest 50 works are
     reachable. ✓
103. **Auth header parsing + stricter JWT validation** ([#8](https://github.com/kararnab/LibraryZ/issues/8)).
     Match the scheme case-insensitively, require `exp`, and pin HS256. ✓
     **Superseded by slice 7.5** ([#21](https://github.com/kararnab/LibraryZ/issues/21)):
     header parsing and JWT validation are now iam's (`httpauth`, `token/jwt`);
     the smoke test `TestMalformedAuthorizationHeaders` keeps the regression cover.
104. **Escape `LIKE` wildcards in the sqlite search fallback** ([#9](https://github.com/kararnab/LibraryZ/issues/9)). ✓

**Slice 7.3 — 2-instance readiness (the next steps after Phase 6).**
105. **Single-runner recommendation training** ([#10](https://github.com/kararnab/LibraryZ/issues/10)).
     Use `pg_try_advisory_xact_lock`, which is safe under pgbouncer
     transaction pooling. Instances that don't get the lock skip the tick.
     No-op on sqlite. Also skips if the model is younger than half
     the retrain interval, so drifting tickers don't each retrain. ✓
106. **S2 — bound resource use during upload sanitization.** (DONE
     2026-10-04; was tracked privately until the fix landed.) pdfcpu fully
     inflates compressed object streams while parsing, and it has no limit
     or hook for this. A ~300 KiB PDF took the heap to ~1 GiB; a slightly
     bigger one would OOM-kill the server. A plain size cap doesn't help
     because the file is tiny. Fix: `sanitize.EnableIsolation`, where PDFs
     are sanitized by re-running the binary in child mode under a hard
     `RLIMIT_AS` (Linux), a timeout and a concurrency semaphore, with a
     minimal environment. Over budget → `413`. We rejected pre-scanning the
     raw PDF for object streams: name escapes (`/Obj#53tm`), encryption and
     filter chains defeat it. Measured: 100 MiB and 450 MiB PDFs pass under
     the 1 GiB default; the parent's heap stays ~1 MiB (it was ~2× the file).
     **Found alongside (S3):** the EPUB script scan truncated entries at
     16 MiB (OPF: 1 MiB) instead of rejecting them, so a `<script>` past
     the cap was never seen. `.svg` entries weren't scanned at all. Both
     fixed. ✓
107. **Liveness vs readiness** ([#11](https://github.com/kararnab/LibraryZ/issues/11)).
     `/health` stays shallow. A new `/ready` pings the DB and storage and
     backs the docker-compose healthcheck and Kong's upstream health checks. ✓

**Slice 7.4 — features + release hygiene.**
108. Download filename from the work title ([#12](https://github.com/kararnab/LibraryZ/issues/12)). ✓
109. Moderator delete/takedown (soft delete, audited) + GC for orphaned
     blobs ([#13](https://github.com/kararnab/LibraryZ/issues/13)). Also closes
     item 97's known gap: a creator may remove their own still-empty work, and
     the NewWork upload flow does so when its upload is rejected. ✓
110. Weighted `ts_rank` relevance ordering on Postgres search ([#14](https://github.com/kararnab/LibraryZ/issues/14)). ✓
111. Short-lived access tokens + refresh + revocation ([#15](https://github.com/kararnab/LibraryZ/issues/15)). ✓
     **Superseded by slice 7.5** ([#21](https://github.com/kararnab/LibraryZ/issues/21)):
     the hand-written token/refresh implementation was replaced by iam's
     sessions. Note the one behavior change: access tokens are now stateless
     by default (no per-request `token_version` check), see item 117.
112. Versioned migrations (sqlite + Postgres), run under a lock
     ([#16](https://github.com/kararnab/LibraryZ/issues/16)). **Framework
     landed early** (goose, Go migrations over GORM, Postgres advisory lock,
     `libraryz migrate`), but under the pre-alpha data policy below the
     baseline (`internal/migrations/baseline`) is still edited in place —
     no numbered migrations or backfills until the first production
     deployment. ✓
113. Unit tests for `catalog`, `auth`, `middleware`, `config`
     ([#17](https://github.com/kararnab/LibraryZ/issues/17)). Each slice above
     adds its own regression tests as it lands; this item covers the rest. Landed:
     package tests for catalog, auth, middleware, config, utils (JWT),
     migrations and runlock; CI reports coverage (not gated) and runs the
     `-tags=postgres` suite against a Postgres service container. ✓
114. Tag **`v0.1.0`** once 7.1–7.3 are merged (CHANGELOG `[Unreleased]` →
     dated section). ✓ 2026-10-11: CHANGELOG cut to `[0.1.0]`, tagged on
     the release PR's merge commit. The pre-alpha data policy below still
     applies; it ends with the first production deployment, not the tag.

**Slice 7.5 — adopt [kararnab/iam](https://github.com/kararnab/iam) for auth**
([#21](https://github.com/kararnab/LibraryZ/issues/21); supersedes the custom
auth of #15 and #8, and covers #6's frontend part).
115. **iam core module, GORM stores.** `internal/auth` wires iam v2.3.0:
     password provider (argon2id, 8–1024 chars, bcrypt upgraded on login),
     bearer sessions, HS256 JWTs (`JWT_SECRET`, `JWT_SECRET_PREVIOUS`), RBAC.
     Not `iam/pgstore` (Postgres-only `TEXT[]`/`JSONB`, raw pgx); instead GORM
     adapters for `iam.UserStore` + `password.CredentialStore` (`users`,
     `user_roles`, `identities`, `password_credentials`) and `session.Store`
     (`sessions`, `session_rotations`), checked by iam's `storetest` suite on
     sqlite and Postgres. User ids stay `uint`, as decimal strings at the iam
     boundary; `middleware.UserID` reads `httpauth.SubjectFrom`. Removed:
     the old auth service, `pkg/utils/jwt.go`, `middleware.Auth/Moderator`,
     `golang-jwt`. Baseline edited in place (pre-alpha). ✓
116. **API.** Login/signup return the token pair in the JSON body (no
     `Authorization` response header); `/auth/refresh`, `/auth/logout`,
     `/auth/logout-all`, `/auth/me`, plus `GET /me/sessions` and
     `DELETE /me/sessions/{id}`. Kong gives `/auth/refresh` its own limit
     (20/min) separate from `/auth/logout` (10/min). Moderator routes use
     `RequirePermission` on role `moderator` (promote via
     `INSERT INTO user_roles`). ✓
117. **Stateless access tokens (trade-off).** `VerifySessionOnAccess` is off:
     logout / logout-all / session revocation stop refreshing immediately,
     but an issued access token stays valid until it expires (≤15 min).
     Before 7.5, logout-all killed access tokens at once via
     `users.token_version` (one lookup per request).
     `LIBRARYZ_VERIFY_SESSION_ON_ACCESS=true` restores immediate revocation
     at one session lookup per request. Revisit if a real
     takedown-of-a-user flow appears. Roles, by contrast, are fresh: iam
     v2.3.0's `LoadSubjectOnAccess` (on by default) reloads the user per
     request, so promotions, demotions and disabling apply at once. ✓
120. **Upstream fixes in iam v2.3.0** ([kararnab/iam#29](https://github.com/kararnab/iam/pull/29),
     issues iam#23–#28, found during 7.5). LibraryZ uses all of them:
     bearer-only httpauth skips cross-origin checks (our `CSRF.Disabled`
     override is gone), `LoadSubjectOnAccess` (fresh roles),
     `SignUpRequest.Profile` (name written with the user row),
     `iam.SubjectDeleter` (failed sign-ups roll back the user), and
     `session.Purger` + `storetest.Purger` for our session store. ✓
     **iam v2.4.0** (iam#31–#36, found in CodeAtlas): the reset-email cap
     runs as `RecoveryConfig.AllowReset` (our copy of iam's throttle keys
     is gone), `iam.NewServices` types `Recovery`, and httpauth's wrapped
     `context.Canceled` turns abandoned auth checks into 499s. Not adopted:
     `InviteAdmin` (open sign-up), `pgstore.Limiter` (Redis already shares
     the limits). `ChangePassword` is adopted as `POST /me/password` +
     Settings › Change password: it keeps this session, ends the others, and
     shares sign-in's throttle (a wrong current password is 403, not 401, so
     the app doesn't refresh its tokens over it). ✓
118. **Login throttling.** iam's per-account (5 failures / 15 min) and
     per-IP (100) limiters with back-off, on Redis via `iam/redisstore`
     (`LIBRARYZ_REDIS_ADDR`), shared by every replica; on top of Kong's
     per-IP route limits. Falls back to per-process memory when unset (fine
     for one instance). The client IP honors `X-Forwarded-For` only from
     `LIBRARYZ_TRUSTED_PROXIES` (compose trusts the private ranges, i.e. Kong). ✓
119. **Frontend.** `ApiClient` uses Ktor's `Auth` plugin
     (`bearer { loadTokens; refreshTokens }` against `/auth/refresh`,
     refreshes serialized and de-duplicated); a rejected refresh clears
     `AuthState` and returns to `Screen.Auth` with a snackbar; signup signs
     in directly. `TokenStore` stays an interface and stores both tokens. ✓

**Sequencing.** 7.1 → 7.2 → 7.3 are each one PR-sized slice and land in
order. 7.4 items are independent and can go in any order after that. 7.5
lands before the `v0.1.0` tag, since it changes the auth API and schema.
Schema changes (#13, #15, #21) went straight into the migration baseline.

**Pre-alpha data policy (decided 2026-10-04).** LibraryZ is not even alpha,
and there is no deployment whose data matters. **Data loss is acceptable
until the first production deployment.** So schema changes don't need
migration, backfill or compatibility work: edit the migration baseline in
place, drop the database and blob volume (`docker compose down -v`) and
re-run `scripts/seed.sh`. The same goes for
API contract changes: old clients aren't supported. This ends when there's a
prod deployment; from then on the baseline is frozen and every schema change
is a new numbered migration (#16).

**Non-goals (Phase 7):** no new product surface beyond takedown, and no
change to the storage backend or to Kong's per-IP rate-limit decision (item 93;
uploads were since moved to a per-account quota, see the 2026-10-10 note there).

### Phase 7.6 — app polish (DONE 2026-10-10 – 2026-10-11)

What the app gained around v0.1.0. These notes were CLAUDE.md's
"Conventions" until 2026-10-11; the rules an agent needs while editing
stayed there, and the history moved here.

**Status as of 2026-10-11.** Frontend ↔ backend wiring (Android +
Desktop) has been functionally complete and under test since 2026-05-26:
auth (sign-up / login + persistent JWT), all read endpoints, create work,
multipart edition upload, edition download (saved to `~/Downloads` on
Desktop, `getExternalFilesDir(DOWNLOADS)/` on Android), PDF preview via
PDFBox / Android `PdfRenderer`. Phase 2's crowdsourcing UI (EditWorkSheet,
ContributionQueueScreen, Browse search with match highlighting), Phase 3's
personal library (`/me/library`, WorkDetail shelf controls, My Library) and
Phase 4/5 discovery (`GET /me/recommendations`, dismiss / undo, the "For
You" screen) are in. Counts that day: 169 backend + 230 frontend tests (+1
with `-tags=eval`, +19 with `-tags=postgres`).

**Password reset + email verification (2026-10-10)** run on iam's
Recovery: `internal/auth/recovery.go` (handlers), `tokens.go`
(`one_time_tokens`, an iam `onetime.Store`), `emails.go` + `templates/`
(branded text + HTML, link **and** code). Mail goes through
github.com/kararnab/onemailer (shared with CodeAtlas). The per-account cap
is 2 min cooldown, 5/day (`account_emails`, row-locked on Postgres).
Compose sends everything to Mailpit. The seed marks demo users verified. Of
the "Future" board, password reset and email verification are built;
notifications aren't.

**App links (2026-10-10).** Platforms hand links to `DeepLinkInbox`
(commonMain; `Root` collects it, so links work while the app is open).
Android: `libraryz://` intent filter + `singleTask` + `onNewIntent`;
verified https App Links only when built with `-Plibraryz.appLinkUrl=…` (a
generated manifest in `androidApp/build.gradle.kts`), with
`assetlinks.json` generated into the web bundle from
`-Plibraryz.androidCertSha256=…`. Desktop: `DesktopLinks.kt`, single
instance (file lock + loopback socket with an owner-only key file in
`~/.libraryz`; `./gradlew run` uses a separate `instance-dev`), macOS
`CFBundleURLTypes` + `setOpenURIHandler`, Linux/Windows register
`libraryz://` on first launch of an installed (jpackage) app. Web: "Open in
the LibraryZ app" on the reset page (`openInApp`). "Have a code?" still
works everywhere.

**Visual system (2026-10-10): "LibraryZ Visual Refresh" from Claude
Design** (https://claude.ai/artifact/SvHwbXULQMdr7fr2E8XiEZ). M3 light/dark
schemes (seed #2E5E4E), Literata (titles, reading text) + Figtree (UI)
bundled as variable TTFs, generated covers (works have no cover images),
reading themes independent of the app theme. Sign-in, Upload, Suggest edit
and the Review queue follow the same canvas (second pass). Upload only
offers what `sanitize.Validate` accepts (PDF/EPUB/TXT, 500 MB), and its
"safety check" step is the wait between the last byte sent and the
response.

**Multiple authors.** The stored `;` string is shown per context: lists and
the reader bar `authorsShort` (≤ 3 surnames, then "Aho et al."), Book
detail "by A, B and C" with each name searching Browse (`authorsFull`;
phone: one button → Authors sheet), covers `coverAuthors{M,L,XL}`; Upload
and Suggest edit enter them as chips (`AuthorChipsField`).

**Two-page reading.** `PageLayout` Auto/Single/Two + "Pair from page 1",
saved per edition on the device (`BookLayouts`, `createReaderLayoutStore`).
Auto = ≥ 840dp and ≥ 1.2× wider than tall, and for text also two 26 em
columns at the current size. `Spreads` pairs like a printed book, landscape
pages alone (`PagedReader.landscapePages`), end card in the empty
right-hand slot. The text reader paginates only in two pages
(`TextSpreadView`); single page still scrolls.

**EPUB reader (2026-10-11)**, pure commonMain with no per-platform code:
`data/Zip.kt` (zip + a puff-style DEFLATE decoder, checked against JDK zlib
by `InflateJvmTest`), `data/Markup.kt` (lenient XHTML tokenizer), and
`data/Epub.kt` / `EpubToc.kt` / `EpubBuilder.kt`, which flatten the spine
into one `AnnotatedString` (headings, emphasis, lists, pictures, tables, a
subset of the book's CSS) with chapters from the nav doc, else the NCX,
else h1–h3, plus any spine document opening with a chapter heading the
contents left out (`unlistedChapters`). So EPUB is a `TextReader` like TXT,
with the same themes, spreads and per-mille position, and the Contents
sheet (`TextPager.goTo` / `offset`) works for both.
- *Pictures:* each `<img>` (and `<svg><image>`, e.g. covers) is one
  `IMAGE_CHAR`; `BookImage` keeps the size read from the header
  (`data/ImageSize.kt`: PNG/JPEG/GIF/WebP/BMP) and re-reads the bytes when
  drawn. `ui/components/BookImages.kt` sizes placeholders per column (block:
  full column width, picture centered, capped to the page / 85% of the
  screen; ≤ 40 px high: inline, 1 em) and decodes only while on screen.
- *Book CSS:* `data/Css.kt` parses linked sheets, `<style>` and `style=""`
  (tag/.class/#id/*, descendant and child; pseudo, attribute, sibling and
  `@media` are dropped). `BookBuilder` honours alignment (center/right;
  left/justify stay the reader's), text-indent, margin/padding-left
  (`TextIndent`), explicit 0 margins (no blank line), `display:
  none|block`, colour, background, weight, style, decoration, small caps.
  Colours are adapted per reading theme at render (`themed`: greys → ink,
  hues kept at ≥ 4:1, highlights toned so ink reads at 4.5:1).
- *Tables* (`BookTable`): `BookText.kt` lays out columns browser-style and
  rows as a placeholder each.
- *Second pass:* absolute font sizes (`Open.scale`, clamped 0.6–2.5,
  `html`/`body` sizes ignored); block background/border → `BookBox`, drawn
  by `Modifier.bookBoxes` behind the lines (text padded 0.6 em in);
  `@font-face` fonts load per platform (`data/Fonts.kt` `loadFont`: Skia
  from memory, Android from a cache file), IDPF/Adobe obfuscation undone
  (`deobfuscate`, own `sha1`), only sfnt (TTF/OTF) accepted, DRM'd fonts
  skipped; "Book's fonts" switch (`ReaderPrefs.bookFonts`). SVG pictures:
  `svgSize` + `rasterizeSvg`. `DecodedImages` is a ~96 MB LRU; pictures
  decode a screen ahead and the next spread's are prefetched.

**Motion (2026-10-11).** Tokens in `theme/Motion.kt` after M3, and
platform reduce-motion settings feeding `LocalReduceMotion`. Navigation in
`Root` became one `AnimatedContent` over the stack's top.

**App icon (2026-10-11).** `frontend/branding/generate_icons.py` draws the
rail's "Lz" mark (Literata 600 from the bundled TTF, Theme.kt's
primaryContainer tile) into every platform's icon: Android adaptive +
monochrome vectors, desktop window PNG + jpackage png/ico/icns
(`composeApp/icons/`), web favicons, and `branding/ios-AppIcon-1024.png`
(there's no Xcode project yet).

**Editable server address.** Triple-tap Settings › Server, or "Server: …"
on sign-in, saved per device (`ServerUrlStore`). Between dev addresses the
session carries over; otherwise the app signs out first.

**Code-quality follow-ups (2026-10-11)** are tracked in
[docs/code-quality-plan.md](docs/code-quality-plan.md): the explicit
in-flight library write, shared Kotlin/Go merge cases, the request-field
bounds audit, cancellation hygiene, splitting the largest app files, and
this CLAUDE.md trim.

### Phase 8 — offline (Android + Desktop; planned 2026-10-11)

Reading shouldn't need the server. What stays online: sign-up / sign-in /
password reset, searching the whole catalogue, upload (quota + safety
check), Suggest edit and the Review queue, fresh recommendations (the
model runs server-side). Everything else should work offline: reading saved
books, My Library, Book detail for library works, and edits to
progress / shelf / status / rating / notes, sent later.

**Slice 8.1 — books on the device (DONE 2026-10-11).** `data/BookCache.kt`:
books by edition id in a private folder (`createBookFiles`: Android
`filesDir/books`, Desktop `~/.libraryz/books`; null on Wasm and iOS, where
the cache does nothing). **A saved book opens from disk and is never
fetched again, online or not**: an edition's file never changes (a new file
is a new edition; storage is content-addressed), so a copy can't go stale.
A downloaded book is kept only if it hashes (`sha256Hex`, pure Kotlin) to
the server's `X-Content-SHA256`; the check runs in the background after the
reader already has the bytes, so it never delays opening. Books you open are
kept automatically; past the limit (Settings › Books on this device: 256 MB
/ 1 GB default / 4 GB / no limit) the least recently opened go first, never
the ones pinned with "Keep offline" on Book detail. Download exports the
saved copy without the server. Device-scoped like reader layouts: books are
public and stay across sign-out.

**Slice 8.2 — the library on the device (core DONE 2026-10-11, in the 8.1
PR).** `LibraryState` saves every entry it sees (with its work and editions)
via `createLibraryStore` (one JSON file, tagged with the server, cleared at
sign-out); when the server can't be reached (`isUnreachable`) `refresh`
shows that copy with an Offline banner instead of an error, so My Library,
Continue reading and resume positions work offline. Browse, unable to load
the catalog, lists the books on the device (`savedWorks`) under "On this
device"; `WorksState.find` falls back to them and the saved library's works,
so Book detail opens offline. Still to do: the last Browse / For You pages. The sync also deletes saved books of editions removed for
**content** (not technical removals), never while one is open. Book detail
says "A newer edition is available" when the work gains one; it never
switches editions by itself (page positions differ).

**Slice 8.3 — edits offline, merged per field (DONE 2026-10-11, in the 8.1 PR).** Writes go through a saved
queue (online it's just empty: one code path). Merging is a per-field
**last-writer-wins map** (a state-based CRDT: merge is commutative and
idempotent, so retries and out-of-order replay are safe). Not OT and not a
text CRDT library: the fields are scalar, and there's no mature KMP port.
Field groups, each with its own stamp: `rating`; `shelf`; `status` +
`started_at`/`finished_at`; `current_page`/`total_pages`/`progress_percent`
(stamped when read, not when synced; newest wins, not furthest, because of
re-reads); removal (a soft-delete marker with its own stamp, so an older
offline update can't bring a book back); `notes`. Stamps are a **hybrid
logical clock** (wall time raised to the newest stamp seen from the server,
a counter, a device id); the server rejects stamps far in the future.
Backend: per-group stamp columns on `user_books` (no Postgres-only types),
soft-delete removal, `PUT` merges per field and returns the merged row;
pre-alpha, so the baseline is edited in place. Notes changed on two devices:
newest wins, but the other text is kept and Book detail offers "Keep this /
Use other / Keep both". Opening a book whose progress on another device is
newer asks "You're on p. 212 on another device — go there?" rather than
jumping. The queue belongs to its user and is sent only while that user is
signed in.
As built: backend `internal/library/stamp.go` (format
`<ms 13>.<counter 4>.<device>`, string order = clock order; stamps > 5 min
ahead are treated as now), per-group `*_stamp` columns + `notes_other` on
`user_books`, `library_removals` (the entry row is still hard-deleted, so the
recommender's raw `user_books` queries need no change), `Upsert`/`Delete`
in a transaction with `FOR UPDATE` on Postgres (`merge_postgres_test.go`
shows changes lost without it). App: `data/Hlc.kt`, `data/LibraryMerge.kt`
(`stampRequest`, `applyLocally` mirroring the server, `coalesce`, `enqueue`),
`LibraryState` queue (saved with the library copy; `sync` stops at
no-connection / 401 / 408 / 429 / 5xx and drops a refused change; retried
every 30 s and on refresh; `signingIn` / `signedInAs` guard the owner),
Book detail's notes choice, and the reader's "You're on p. N on another
device — Go there" (`LibraryState.resumePoint`, this device's own last
spot kept per work).

**Slice 8.4 — offline in the UI (DONE 2026-10-11, in the 8.1 PR).**
`ApiClient.reachable` (Compose state) is set by every request through an
`HttpSend` interceptor: no answer (`isUnreachable`) → false, any answer →
true; `ping()` asks `GET /health`. While offline the app pings every 15 s;
when the server answers again it re-fetches the library (sending the queue
first) and the catalog. One `OfflineStrip` above every framed screen says
what still works and how many changes are waiting, with "Try again" (it
replaced the per-screen Offline banners). `Navigator.guard` +
`needsConnection` stop Upload / Add edition, Suggest edit, the Review queue
and For You from opening offline, with a snackbar saying why.

**Deferred: Web.** Starting offline needs a service worker caching the Wasm
bundle and pdf.js (now from cdnjs), and books in OPFS / IndexedDB under the
browser's quota. iOS waits for a Mac.

### Phase 9 — product maturity (planned 2026-10-13)

Came out of a product-maturity review after Phase 8. The engineering
(sync, sanitization, quotas, HA prep, the reader) is ahead of the product.
What's missing is mostly what a public deployment and its readers need.
Slices are in priority order: 9.1 and 9.2 gate the first production
deployment (which also ends the pre-alpha data policy), and 9.3 gates
store releases. No issues are filed yet.

**Slice 9.1 — launch blockers: legal, abuse, accounts.**
121. **Reader reports.** A "Report" action on Book detail (and the
     reader's menu): reason (copyright, illegal, spam, broken file) +
     free text, into a moderator queue next to contributions. Rate-limited
     per account. A report links to the existing takedown (`Removal`) so
     resolving one records `content` vs `technical`.
122. **Copyright notice intake.** A public notice form/endpoint (no account
     needed) for rights holders, a counter-notice path for the uploader,
     and a repeat-infringer rule: N `content` takedowns of a user's uploads
     disables uploads (then the account). Needs a decision on the notice
     agent and jurisdiction before building.
123. **Terms of Service + Privacy Policy.** Served by the backend and linked
     from sign-up (accepting them is recorded with a version), Settings ›
     About, and the Upload sheet (the uploader states they have the rights).
124. **Account deletion.** `DELETE /me` (password re-check). Removes the
     user's library, sessions, tokens and roles. Uploaded editions and
     approved contributions stay, unattributed. Required by GDPR/DPDP and
     the Play Store. Settings › Account › Delete account.
     **DONE (2026-11-29)** in `internal/account`: one transaction; pending
     and rejected suggestions go too, kept rows point at user id 0
     (`account.DeletedUser`), nullable references become NULL. The app
     offers the data download first. ✓
125. **Data export.** `GET /me/export`: library, notes, ratings, shelves,
     contributions as JSON (+ a CSV of the library). Also the basis for
     9.5's import/export. **DONE (2026-11-29)**: `GET /me/export` (account,
     library, suggestions, uploads, works created, dismissals, sessions; no
     secrets) and `GET /me/export/library.csv` (formula-safe cells);
     Settings › Download your data. ✓
126. **Change email / change password while signed in.** Email change
     re-verifies the new address and notifies the old one; password change
     revokes other sessions (iam already supports logout-all).
     **DONE (2026-11-29)**: password change earlier (`POST /me/password`);
     email change is `POST /me/email` (password re-checked) →
     `users.pending_email` + a verification token for the new address →
     the existing `/auth/email-verification/complete` switches the account
     and tells the old address. Settings › Change email. ✓

**Slice 9.2 — run it in production.**
127. **Metrics.** Prometheus `/metrics` (not routed through Kong): request
     rate/latency/status per route, DB pool, upload sanitization outcomes and
     child-process kills, quota refusals, trainer runs and duration, blob GC.
     **DONE (2026-10-13)** in `internal/obs` + Prometheus/Grafana in compose
     ([docs/observability.md](docs/observability.md)). Upload outcomes and
     quota refusals come from per-route status counts (400/409/413/429);
     sanitizer child kills don't have a metric of their own yet. ✓
128. **Tracing + structured request logs.** OpenTelemetry spans per request
     and DB call, a request id that Kong sets and logs carry. **Logs and
     request ids DONE (2026-10-13)** (slog JSON, Kong correlation-id,
     route-template access log). Tracing still to do.
129. **Error reporting.** Backend panics and 5xx, plus app crashes and
     unexpected exceptions (Android, Desktop, Wasm), to an error tracker.
     Opt-in in the app (Settings), and never with tokens, links or file
     contents (same rule as the mail logs). **DONE (2026-10-13)**: our own
     backend is the tracker (`internal/telemetry`: crash groups by
     fingerprint, scrubbed stacks, no messages), opt-in asked once at first
     launch; backend panics are recovered, logged with their stack and
     counted. Forwarding to Sentry later is a `telemetry.Sink` adapter. ✓
130. **Alerting.** On `/ready`, 5xx rate, p95 latency, disk / bucket usage,
     a stale recommendation model, and a failed backup. **Rules DONE
     (2026-10-13)** (`deploy/prometheus/alerts.yml`); disk/bucket and backup
     alerts wait for 131/132, routing (Alertmanager) for the deployment.
131. **Backups + restore drill.** Postgres base backups + WAL archiving
     (PITR) and bucket replication/versioning to a second location. A
     scripted restore into a scratch stack, run on a schedule; a backup
     nobody has restored doesn't count.
132. **Production deployment.** A production compose (or equivalent) with
     TLS on Kong, secrets out of the environment file, pinned images, and
     a documented first-deploy + rollback runbook. CD: build and push images
     on tag, then `scripts/rolling-deploy.sh` on the host.

**Slice 9.3 — release and distribution.**
133. **Release workflow.** On a `v*` tag: signed Android AAB/APK, desktop
     installers (deb/rpm, msi, dmg when a Mac runner is used), the Wasm
     bundle, the backend image, and release notes from CHANGELOG.md.
134. **Hosted web app.** The Wasm production bundle served by Kong (or a
     static host) with caching headers; `LIBRARYZ_PUBLIC_URL` points at it
     instead of the dev server.
135. **Play Store listing.** Store assets, data-safety form (depends on
     9.1), content rating, internal → closed testing track.
136. **Update awareness.** The app learns the latest version from the
     server (`/health` or a `/version`) and offers the update on Desktop;
     the backend can refuse clients below a minimum version with a clear
     message.
137. **iOS decision.** Either get a Mac (or a macOS CI runner) to link and
     run it, or mark iOS unsupported until then. It has never run.

**Slice 9.4 — moderation and admin.**
138. **Admin endpoints + screen.** Grant/revoke `moderator`, disable /
     enable a user, list a user's uploads and contributions. Replaces the
     SQL in AGENTS.md's "Moderator promotion (v0)". Admin is a new role,
     not every moderator.
139. **Audit log.** Who removed, restored, approved, rejected, promoted or
     disabled what, and when, browsable by moderators. Takedowns already
     keep who/why on the row; this collects all moderator actions.
140. **Undo a takedown.** Restore a removed work/edition (before blob GC
     runs); today a `content` removal is permanent.
141. **My contributions.** A screen over the existing
     `GET /me/contributions`: pending / approved / rejected with the
     moderator's reason, so contributors learn why. Reverses the
     Phase 2 "out of scope" call now that crowdsourcing needs retention.
142. **Spam handling.** Bulk-reject a user's pending contributions and
     take down their uploads in one action.

**Slice 9.5 — catalog and library depth.**
143. **Authors as entities.** An `authors` table + `work_authors` join
     (replacing the `;` string), author pages listing their works, and
     contributions that can merge duplicate authors.
144. **Series.** Series + volume number on works; Book detail shows the
     series and the next volume.
145. **Metadata import at upload.** Prefill title, authors, description,
     subjects and cover from OpenLibrary by ISBN (or the EPUB's OPF); the
     uploader confirms.
146. **More formats.** CBZ (comics; images only, so it fits the sanitizer)
     first, then MOBI/AZW3 (convert to EPUB on upload, DRM refused). DJVU
     last. Each needs a sanitizer and reader path; the Phase 1 dropdown
     already promises them.
147. **Facets in Browse.** Filter by language, subject/tag, format and
     author; sort by rating and popularity, not only relevance/newest.
148. **Similar books** on Book detail from the item-neighbor tables the
     trainer already writes.
149. **Library import/export.** Goodreads CSV and Calibre import (matched
     to works by ISBN, unmatched ones listed); export uses 9.1's export.
150. **Multiple shelves + reading stats.** Shelves become a set (tags on the
     entry, its own CRDT field group), plus a yearly goal and
     books/pages-read stats from progress stamps.

**Slice 9.6 — reader depth.**
151. **Bookmarks and highlights with notes.** Anchored to a location
     (PDF page + rect; text: chapter + character offset), synced as a new
     add-wins set in the library merge (`merge_cases.json` gets cases).
152. **Search in book.** Text reader: over the built text; PDF: pdf.js /
     PDFBox / `PdfRenderer` text where available.
153. **Lookup and read aloud.** Dictionary/selection lookup via the
     platform where there is one; text-to-speech for the text reader.

**Slice 9.7 — quality and reach.**
154. **Accessibility pass.** Screen readers (TalkBack, Orca/NVDA via
     Compose's desktop a11y, browser a11y on Wasm): labels on every
     icon-only control, reading order, focus. Font scaling to 200%,
     contrast of the reading themes, and full keyboard navigation on
     Desktop and Web. Add semantics assertions to commonTest.
155. **Localization.** Move UI strings into Compose resources
     (`composeResources/values/strings.xml`) and backend email templates
     into per-locale files; ship English, add a second locale to prove it.
156. **Web offline.** The deferred part of Phase 8: a service worker for the
     bundle and pdf.js, saved books in OPFS/IndexedDB.
157. **Product analytics (privacy-respecting, opt-in).** A handful of
     counted events (search with no results, upload abandoned, book opened,
     recommendation opened/dismissed) to decide what to build next, and an
     online check of MF vs the popularity fallback to complement the
     offline `-tags=eval`. **Events DONE (2026-10-13)**: the closed catalog
     `internal/telemetry/catalog.json`, opt-in, Grafana panels. The MF vs
     popularity online check still to do (needs the recommendation source
     as an enum prop).
158. **First run + seeding.** An empty catalog and a cold-start recommender
     make a poor first impression. A one-shot import of public-domain books
     (Standard Ebooks / Project Gutenberg) through the normal sanitize path,
     and an onboarding step that asks for a few liked subjects to seed
     For You.

## Storage: do we need erasure coding?

**No, not for any phase we've planned.** Erasure coding (Reed-Solomon etc.) is
a durability/efficiency technique used *inside* large object stores. It's
relevant only when:

- We're self-hosting object storage at scale (multi-node MinIO, Ceph, SeaweedFS)
  and want better disk efficiency than 3x replication, **or**
- We're building the storage layer ourselves across multiple disks/nodes.

For LibraryZ we should never be in either situation. The right ladder:

| Stage              | Storage                                  | Durability handled by | Status |
|--------------------|------------------------------------------|------------------------|--------|
| Phase 1 (local)    | Local filesystem under `STORAGE_DIR`     | Disk + filesystem backup | superseded by Self-host; `Local` now exists only as the test/dev fallback (smoke tests, host-mode `go run` without S3 env) |
| Self-host          | Single-node MinIO                        | MinIO (replication mode) | **current prod backend** (`S3`, 2026-05-27) |
| Self-host at scale | MinIO distributed mode                   | MinIO (EC under the hood) | config change only |
| Cloud              | S3 / R2 / B2                             | Provider (11 nines)    | config change only (S3-compatible) |

The `internal/storage.Storage` interface exposes `Put`/`Get`/`Delete`/`Exists`
and nothing about replication or coding — the backend owns that. Moving to
distributed MinIO or a cloud bucket is a config change (point `LIBRARYZ_S3_*`
at the new endpoint), not a code change. So: ignore EC. **Presigned URLs were
considered and skipped** — downloads stream through the backend
(`GET /editions/{id}/download`), which is fine while downloads are public and
files are ≤500 MiB; revisit (add a `SignedURL` method + client redirect) only if
backend egress bandwidth becomes the bottleneck.

## Decisions made during Phase 1 (all four questions resolved)

- **Auth → JWT, not session cookies.** Bearer-token works uniformly across
  Android / Desktop / Wasm / iOS; cookies would have needed per-platform
  storage and CORS `credentials: include` plumbing. JWT lives in
  `TokenStore` (file on Android/Desktop, localStorage on Wasm,
  NSUserDefaults on iOS). Revisit only if we ever serve an HTML UI from
  the backend itself.
- **File size cap → 500 MiB default**, configurable via
  `LIBRARYZ_MAX_UPLOAD_BYTES`. **Formats permissive** — backend doesn't
  validate; UploadSheet's AddEdition dropdown lists
  PDF/EPUB/MOBI/AZW3/DJVU/CBZ/TXT. NewWork infers from filename.
- **Dedup → yes, by sha256.** `internal/storage/local.go` content-addresses
  by hash; `catalog.Service.AddEdition` returns the existing edition row
  if the hash already exists. Verified in `storage_test.go` (`TestLocalPutDedups`).
  **Superseded 2026-10-04 (Phase 7, item 97):** storage still dedups, but a
  duplicate upload now gets `409 Conflict` instead of silently returning the
  existing edition, which could belong to a different work.
- **Frontend → API-only Compose Multiplatform**, no HTML/htmx alongside.
  Wasm covers "I want it in a browser" cleanly enough that a separate
  server-rendered UI doesn't pay for its complexity.
