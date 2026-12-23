# Development

## Requirements

- JDK 21
- Android SDK with platform 37, NDK 27.3.13750724, and CMake 4.1.2
- PowerShell 7, to fetch the native dependencies

## Setup and build

```powershell
tools/setup-native.ps1          # fetches the pinned llama.cpp revision into .deps/ and Termux's PRoot into app/src/main/jniLibs/
./gradlew testDebugUnitTest lintDebug assembleRelease
```

Release builds are signed with the standard Android debug key, so updates install over earlier builds without losing saved accounts.

## Device tests

`app/src/androidTest` holds real-hardware checks. Each one skips itself unless its input is supplied.

- `LocalInferenceTest` downloads a model, runs offline inference, and checks Stop. Pass `-e modelUrl`, `-e modelSha`, and `-e modelName`.
- `MessageActionsTest` checks the screen reader actions on real message rows. `RegenerateLiveTest` sends one real request with the default account when run with `-e live true`.
- `LocalAgentLiveTest` installs the on-device agent and answers its questions on screen. Pass `-e agent true` and serve a test model on port 4199 with `adb reverse tcp:4199 tcp:4199`.
- `ProvisionAccounts` and `ProvisionProfiles` import developer data from `bp-accounts.json` and `bp-profiles.json` in the app's files directory. Write the file with `adb shell run-as`, so keys never appear on a command line. Each file is deleted after import.

## Coding agents

`agent/OpenCodeBackend.kt` speaks the OpenCode 2 HTTP API, checked against 2.6.7. The server's event stream has no replay, so after a lost connection the backend reads the session again and never sends the prompt again. `agent/LocalAgent.kt` installs and runs the same server on the device through PRoot, which must stay in the APK's native libraries because Android runs programs only from there.

`agent/CliAgents.kt` runs Claude Code (checked against 2.1.357) and Codex (0.180.0), one program run for each message, over their line protocols. A project can come from anywhere, so its own settings must never load: they can allow actions or start programs without asking. Claude Code gets `--setting-sources user`. Codex threads start with the `read-only` sandbox, because starting one with write access marks the project as trusted; the turn itself then runs without Codex's sandbox, which Android cannot provide, and asks for every action. OpenCode gets `OPENCODE_DISABLE_PROJECT_CONFIG`. `LocalAgentLiveTest` checks this with a hostile project; run it after every change here.

Android's network security policy cannot allow plain HTTP for a private address range, so the policy is open and each client checks its own addresses. A new network client must do the same.

## Rules

- Accessibility is product behavior. A change is not complete until it is checked with a real screen reader.
- Never silently resend a prompt or replay a device action.
- Samsung SDK support stays unavailable until the authorized SDK is integrated.
