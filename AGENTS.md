# Euria Android

## Project Snapshot

Modular Android application for Euria (an AI chat assistant) by Infomaniak. Uses MVVM architecture with Hilt DI, Jetpack Compose UI, and a WebView to render the Euria web app. Supports 2 build flavors (standard, fdroid) via Gradle composite builds with the Infomaniak Core library.

**Language**: Kotlin (100%), Jetpack Compose (primary UI), minimal XML

**Key Architecture**: MVVM + WebView-centric, Hilt dependency injection, JavaScript bridge for native↔web communication

## Repository Structure

```
android-euria/
├── Core/                    # Git submodule — shared Infomaniak library (see Core/AGENTS.md if present)
│   └── build-logic/        # Composite build — Gradle convention plugins (included via pluginManagement)
├── app/                     # Main Euria application
│   └── src/
│       ├── main/java/com/infomaniak/euria/
│       │   ├── data/               # Local persistence (LocalSettings via SharedPreferences) and API models
│       │   ├── di/                 # Hilt DI modules (CoroutinesDispatchersModule, CoroutinesQualifiers)
│       │   ├── network/            # ApiRepository (extends Core's ApiRepositoryCore)
│       │   ├── services/           # WorkManager workers (DeviceInfoUpdateWorker)
│       │   ├── ui/                 # Compose screens and components
│       │   │   ├── components/     # Reusable Compose components (buttons, dialogs)
│       │   │   ├── login/          # Onboarding and cross-app login screens
│       │   │   ├── noNetwork/      # No-network error screen
│       │   │   ├── theme/          # EuriaTheme, colors, typography, shapes
│       │   │   └── widget/         # App widget (EuriaAppWidgetProvider)
│       │   ├── upload/             # File/image upload manager (UploadManager)
│       │   ├── utils/              # AccountUtils, WebViewUtils, OkHttpClientProvider, extensions
│       │   ├── webview/            # JavascriptBridge, CustomWebViewClient, CustomWebChromeClient
│       │   ├── MainActivity.kt     # Single-activity entry point, owns the WebView lifecycle
│       │   ├── MainApplication.kt  # @HiltAndroidApp, initialises Core modules
│       │   ├── MainViewModel.kt    # @HiltViewModel, user state & WebView interaction
│       │   ├── EuriaUrls.kt        # Centralised URL constants (env-aware)
│       │   └── MatomoEuria.kt      # Analytics tracking
│       └── standard/               # Flavor-specific sources (Firebase push notifications)
├── build.gradle.kts                # Root build — SDK versions, shared extras
├── settings.gradle.kts             # Includes :app, composite build for Core/build-logic
├── env.example.properties          # Template for local env config (Sentry token)
└── AGENTS.md                       # This file
```

## Build Commands

```bash
# Build standard debug APK
./gradlew :app:assembleStandardDebug

# Build F-Droid debug APK
./gradlew :app:assembleFdroidDebug

# Run unit tests
./gradlew :app:test

# Check compilation only (fast feedback)
./gradlew :app:compileStandardDebugKotlin

# Clean
./gradlew clean

# Install on connected device
./gradlew :app:installStandardDebug
```

## Universal Conventions

- **Kotlin style**: Official Kotlin style guide; follow IDE defaults and existing code conventions
- **Commit format**: Conventional commits enforced — `<type>[(<scope>)]: <Uppercase message>`. Allowed types: `feat`, `fix`, `chore`, `docs`, `style`, `refactor`, `perf`, `ci`, `test`. The message after `: ` **must start with an uppercase letter or digit** (e.g. `feat(auth): Add login support`).
- **Branch strategy**: Feature branches → main; open an issue before a PR
- **PR requirements**: CI must pass; one review required
- **Never commit**: `env.properties`, API tokens, `local.properties`, or any credentials

## Security & Secrets

- `env.properties` is gitignored; copy from `env.example.properties` and fill in your Sentry auth token
- Authentication tokens are managed by `Core:Auth` (Room-backed `UserDatabase`) via `AccountUtils`
- The WebView authenticates the user by injecting an `USER-TOKEN` cookie via `WebViewUtils.setTokenToCookie()`
- Never log or surface raw `ApiToken` / `accessToken` values in non-debug builds

## Architecture Deep Dive

### Single-Activity / WebView Model

Euria is a **thin Android shell** around a web application hosted at `https://euria.infomaniak.com`.

- `MainActivity` hosts a single full-screen Compose `WebView` (from `Core:Webview`)
- The web app and the native shell communicate via a `JavascriptBridge` (registered as `window.euria`)
- Native → Web: `WebView.evaluateJavascript(...)` calls JS functions (`goTo`, `prepareFilesForUpload`, `fileUploadDone`, `fileUploadError`, etc.)
- Web → Native: `@JavascriptInterface` methods in `JavascriptBridge` (`logIn`, `logout`, `ready`, `openCamera`, `cancelFileUpload`, etc.)

### MVVM Pattern

| Layer | Class | Responsibility |
|-------|-------|----------------|
| View | `MainActivity`, `EuriaMainScreen`, Compose screens | UI rendering, system events |
| ViewModel | `MainViewModel`, `CrossAppLoginViewModel` | State management, business logic |
| Data/Utils | `AccountUtils`, `LocalSettings`, `ApiRepository`, `UploadManager` | Persistence, network, uploads |

### State Management

- ViewModel state exposed as `StateFlow` and consumed with `collectAsStateWithLifecycle()`
- One-shot events use `Channel(Channel.CONFLATED)` (e.g. `webViewQueries`, `cameraLaunchEvents`, `filesToShare`)
- Compose `mutableStateOf` is used for transient UI flags directly on the ViewModel (e.g. `launchMediaChooser`, `hasSeenWebView`)

### Dependency Injection

- All Hilt entry points use `@AndroidEntryPoint` / `@HiltViewModel`
- `CoroutinesDispatchersModule` provides `@IoDispatcher`, `@MainDispatcher`, `@DefaultDispatcher` qualifiers
- `LocalSettings` is `@Singleton` and injected via constructor
- `UploadManager` is `@Singleton` and injected into `MainActivity`

### User / Auth Flow

1. `AccountUtils` (singleton, extends `Core:Auth:CredentialManager`) stores the current `User` in a Room DB
2. On app start `MainViewModel.initCurrentUser()` fetches the current user; `userState` derives from `AccountUtils.getCurrentUserFlow()`
3. If not logged in → `OnboardingScreen` (cross-app login or web login via `InfomaniakLogin`)
4. After login → token and language are injected as cookies; the WebView loads `EURIA_MAIN_URL`
5. Logout clears cookies, `WebStorage`, and removes the user from the DB

### File Upload

`UploadManager` prepares camera captures and handles file shares. For logged-in file shares, its native upload flow:
1. Retrieves `organizationId` via `getCurrentOrganizationId()` JS call, retrying for up to 2 seconds when a native user
   exists because the Web app briefly reports no organization while `goTo("/")` navigates
2. Calls `prepareFilesForUpload(...)` JS to get the list of accepted file IDs
3. Uploads via `POST /api/1/accounts/{organizationId}/files` (multipart) with a 1-minute timeout, using the URL's WebView cookies. Production and preproduction use the exact cookie name `EURIA-API-XSRF-TOKEN` for `X-XSRF-TOKEN`. Fall back to `XSRF-TOKEN` only when that cookie is absent, not when it is empty or conflicting. The upload client does not follow redirects.
4. Reports success/failure back to the web app via `fileUploadDone` / `fileUploadError` JS calls
5. Parallel uploads are capped at **2 concurrent** uploads (via `Semaphore(2)`)

Camera capture uses `TakePicture` with an `EuriaFileProvider` URI instead of the `TakePicturePreview` thumbnail.
For both logged-in and guest users, `openCamera` clicks the existing Web file input while its transient user
activation is valid, keeps the `onShowFileChooser` `ValueCallback` and suppresses the native picker, then launches
`TakePicture`. Images are re-encoded to strip EXIF/GPS metadata and resized to a maximum of 2500 px on their longest
side, preserving ratio and orientation, before the URI is delivered to the stored callback. Camera photos do not use
the native multipart upload path. Cancellation or resize failure returns `null` and deletes the file. If the callback
is lost during activity or process recreation, the app shows an error and deletes the pending file instead of
re-clicking without user activation. Delivered files are removed by lifecycle-independent stale-file cleanup.
The widget camera action has no Web user activation either: it launches its own `TakePicture`, resizes the photo the
same way, then sends it through the share flow below.

Guest share intents have no Web user activation, so they cannot use the file chooser callback. When no native user or
organization is available, `UploadManager` uses a Base64 `DataTransfer` handoff capped at 2 MB; larger files show
`guestFileTooLarge`. Logged-in shares retain the native upload flow above. These Web handoffs rely on the Web page
exposing a file input.

### Theming

- `EuriaTheme` wraps Material 3, supports light/dark/medium-contrast/high-contrast color schemes
- Custom colors are defined in `CustomColorLight` / `CustomColorDark` and accessed via `LocalCustomColorScheme`
- Dynamic colors are **disabled** (`dynamicColor = false`)

### Build Flavors

| Flavor | Description |
|--------|-------------|
| `standard` | Google Play — includes Firebase push notifications (`Core:Notifications`) |
| `fdroid` | F-Droid — no proprietary dependencies |

The active `ApiEnvironment` is selected at runtime: `PreProd` for debug builds, `Prod` for release builds (see `MainApplication`).

## Key Integration Points (Core modules used)

| Core Module | Usage |
|-------------|-------|
| `Core:Auth` | OAuth2 / token management, `CredentialManager`, `TokenAuthenticator` |
| `Core:Network` | `NetworkConfiguration.init()`, `NetworkAvailability`, OkHttp client |
| `Core:Common` | Extensions, `AssociatedUserDataCleanable`, `SharedValues` |
| `Core:Ui:Compose` | `WebView` composable, `CallableState`, bottom-sheet theme |
| `Core:Ui:View` | `toDp` utility |
| `Core:CrossAppLogin:Back/Front` | Cross-app account handoff (service + UI) |
| `Core:TwoFactorAuth:Back/Front` | 2FA approval bottom sheet |
| `Core:Onboarding` | Onboarding screen wrapper |
| `Core:Sentry` | `SentryLog`, `configureSentry` |
| `Core:Matomo` | Analytics base class |
| `Core:InAppReview` | In-app review flow |
| `Core:Webview` | `WebView` Compose component |
| `Core:Notifications:Registration` | Push notification token registration (standard flavor only) |
| `Core:SharedValues` | `SharedValues` interface for `SharedPreferences`-backed settings |

## Quick Find Commands

```bash
# Find ViewModels
rg -n "class.*ViewModel" app/src/

# Find Hilt entry points
rg -n "@AndroidEntryPoint|@HiltViewModel" app/src/

# Find JavaScript bridge methods
rg -n "@JavascriptInterface" app/src/

# Find Compose screens
rg -n "@Composable" app/src/ -l

# Find all API routes
rg -n "ApiRoutes" app/src/

# Find strings resources
rg -n "R\.string\." app/src/main/

# Find WorkManager workers
rg -n "class.*Worker" app/src/
```

## Definition of Done

- [ ] Code compiles without warnings: `./gradlew :app:compileStandardDebugKotlin`
- [ ] Unit tests pass: `./gradlew :app:test`
- [ ] No hardcoded strings in UI — use `strings.xml` / string resources
- [ ] All new UI built with Jetpack Compose; no new XML layouts
- [ ] New features follow MVVM — logic lives in `ViewModel`, not in `Activity` or `@Composable` functions
- [ ] Hilt DI used for all injectable dependencies
- [ ] Background work uses `WorkManager` or coroutines launched from a `ViewModel`/`applicationScope`
- [ ] Native↔Web interactions go through `JavascriptBridge` and documented JS function contracts
- [ ] No secrets or tokens committed (verify `env.properties` is gitignored)

## Learned Preferences

> This section is maintained by AI agents. Add entries here when a review or PR reveals a preference, convention, or pattern that should be remembered for future work.

<!-- Format: `- **<topic>**: <concise rule or preference>` -->

- **AGP 9 / built-in Kotlin**: Since the migration to AGP 9 (Kotlin 2.4.10, compileSdk 37, Gradle 9.7.1), AGP's built-in
  Kotlin support is used — do **not** apply `org.jetbrains.kotlin.android` (`libs.plugins.jetbrains.kotlin.android` /
  `core.plugins.kotlin.android`) in any module's `plugins {}` block; it is no longer required and fails the build if
  applied alongside AGP 9. `kotlin-parcelize` (`core.plugins.kotlin.parcelize`) must still be applied explicitly wherever
  `@Parcelize`/`@RawValue` types are used or referenced transitively.
- **Hilt uses KSP, not kapt**: `kapt` is incompatible with AGP 9 (fails with `Android BaseExtension not found` when
  Hilt's Gradle plugin is applied). Use `core.plugins.ksp` + `ksp(core.hilt.compiler)` /
  `ksp(core.hilt.androidx.compiler)` instead of `core.plugins.kapt` + `kapt(...)`. Also use Core's Hilt version
  (`core.plugins.dagger.hilt`, `core.hilt.android`, `core.hilt.work`) rather than a locally pinned Hilt version in
  `gradle/libs.versions.toml` — older Hilt versions (e.g. 2.57.2) are incompatible with AGP 9.

