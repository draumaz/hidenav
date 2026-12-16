# HideNav v1.0.3

A bug-fix release since v1.0.2, focused on a persistent Recents popup.

## What's Changed

### Bug Fixes
- **Fixed the app-switcher task menu getting stuck until reboot**: Holding `DISABLE_HOME` makes Pixel Launcher host overview in its fallback `RecentsActivity` task. On Android 17 that host can leave a task-menu popup attached to its views after actions such as "App info", and because the task is reused the popup reappears on every later overview visit. HideNav's shell service now removes that background recents host task once overview exits, so the next overview starts fresh. Verified on a Pixel 9 (Android 17): five App info → back → recents cycles each got a fresh host with no stuck popup, with and without "Show outside apps".

### Other Changes
- **Support button**: Added a "Support on Ko-fi" button to settings.
- **Release builds are now signed with a release key** via the gitignored `keystore.properties` (falls back to the debug key only when no keystore is configured).

**Full Changelog**: https://github.com/draumaz/hidenav/compare/1.0.2...1.0.3

### Downloads
- `hidenav-1.0.3-release.apk`
