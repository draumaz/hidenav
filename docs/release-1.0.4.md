# HideNav v1.0.4

A reliability, polish, and dependency update release since v1.0.3.

## What's Changed

### Reliability & Bug Fixes
- **Serialized shell service flag changes and Circle to Search replay**: `DISABLE_HOME` updates, `checkForeground` fallback, and `longPressHandle` replay now all run on the shell handler thread with a `liftingForReplay` guard and `finally` cleanup so concurrent toggles can't race or leave replay stuck. Fixed injected tap `ACTION_UP` timing and clamped negative delays.
- **Non-blocking app respawn**: Moved app-respawn shell commands off the shell handler thread onto a dedicated executor with `/dev/null` I/O redirection so task and gesture handling never stalls.
- **No startup/respawn pill flicker**: With "Show outside apps" enabled, HideNav now waits for the initial foreground report before toggling the pill on startup or respawn.
- **Improved bridge and keep-alive recovery**: Moved `SYSTEM_ALERT_WINDOW` shell grants off the main thread, improved dead-binder recovery and bind timeouts, and tracked `KeepAliveService` live state so HideNav self-heals if the service is stopped externally.
- **Touch zone hardening & dynamic sizing**: Prevented tap pass-through self-tap loops, fixed cover-fade vs. hold and multi-touch edge cases, and switched overlay sizing to public `WindowMetrics` with dynamic configuration updates.
- **Hardened luminance capture**: Guarded against invalid crop rects and bitmap leaks, with fallback from Android 17's `ScreenCaptureInternal` to Android 14–16's `ScreenCapture` API.

### UI & Polish
- **Localization & semantics**: Localized the "Support on Ko-fi" button (including Russian) and removed dead click feedback and disabled wrapper semantics on non-interactive status and switch rows.
- **Lint & manifest cleanup**: Validated `BootReceiver` broadcast actions, added explicit `dataExtractionRules` for `settings.xml`, and removed obsolete API-level resource qualifiers.

### Dependencies
- Updated Gradle to 9.9.4, AGP to 9.5.3, Kotlin to 2.5.0, `core-ktx` to 1.20.0, `activity-compose` to 1.13.1, and Compose BOM to `2026.12.00`.

**Full Changelog**: https://github.com/draumaz/hidenav/compare/1.0.3...1.0.4

### Downloads
- `hidenav-1.0.4-release.apk`
