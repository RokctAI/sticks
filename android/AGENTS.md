# Android files in this repo: rules

- `MainActivity.kt`, the `*Bridge.kt` files, `NotifyLook.kt` and
  `proguard-rules.pro` are copies of the SDKs' templates (RokctAI/core and
  RokctAI/agent, `*/dart/templates/android/`). The composer never refreshes a
  file that is already here, so change the template first, then copy it here in
  the same round (queue item 310).
- Every compose compares the files here with the SDKs' templates and stops when
  a copy is old, so no release goes out with one. A file Sticks changes on
  purpose is in `.rokct/config/own_files.json` with the reason. When its
  template changes, the compose stops too: bring over what Sticks needs, then
  put in the new hash that it prints.
- One press (holding the phone's assistant button to open Sticks) is
  comms_sdk's `OnePressBridge.kt`. The assistant entry, `.SticksAssist` in
  `AndroidManifest.xml`, belongs to this app and keeps that name: a phone lists
  every app that has such an entry (comms_sdk
  `presentation/blind/AGENTS.md`).
- A merge here starts a build that publishes an app release. Merge with
  `[skip ci]` in the commit message, unless Ray asked for a release (queue
  item 313). Keep the PR a draft until its Auto Merge check has finished, or
  the merge bot merges it first without that marker.
