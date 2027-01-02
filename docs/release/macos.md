# macOS release: signing, notarizing and trials

Delivers STARTUP.md Milestone 5 (macOS build) and decisions D3, D4 and D9. Entitlements: [technical guide](../technical-guide.md) section 4 **[DOCUMENTED]**.

## What the script does

`scripts/package-mac.sh` builds `build/mac-release/Keylapse-<version>-<build>-arm64.dmg` on an Apple silicon Mac with JDK 21. Bundle ID `io.github.brianm998.keylapse`, minimum macOS 14, icon `packaging/macos/keylapse.icns` (drawn by `packaging/macos/make-icon.py`, our own artwork).

| Mode | How | Result |
|---|---|---|
| Test build | no credentials | `Keylapse-<version>-<build>-arm64-UNSIGNED-test.dmg`, ad-hoc signature, blocked on other Macs |
| Signed | `KEYLAPSE_SIGN_IDENTITY="Developer ID Application: Name (TEAMID)"` | every program and library signed with the hardened runtime |
| Notarized | also `KEYLAPSE_NOTARIZE=1 KEYLAPSE_NOTARY_PROFILE=<profile>` | sent to Apple, ticket stapled, `spctl --assess` must accept the app |

`KEYLAPSE_SIGN_KEYCHAIN` names a non-default keychain. Create the notary profile once with `xcrun notarytool store-credentials <profile>`; the secret stays in the keychain. Never put credentials in the repository, logs or reports. Notarizing sends the build to Apple: run it only when the owner agrees.

In CI (`package.yml`) notarization uses an App Store Connect API key instead of a profile: `KEYLAPSE_NOTARIZE=1 KEYLAPSE_NOTARY_KEY=<AuthKey.p8> KEYLAPSE_NOTARY_KEY_ID=<id> KEYLAPSE_NOTARY_ISSUER=<uuid>`. Without those variables the script behaves as before. **[UNTESTED]**

The script checks, and stops on failure: every Mach-O file has an arm64 slice; (signed) every one has the hardened runtime flag; the app has the `com.apple.security.automation.apple-events` entitlement, `NSAppleEventsUsageDescription` and the right bundle ID; the dmg verifies. Compose Desktop's signing settings (`app/build.gradle.kts`) sign what Compose knows; the script then signs FFmpeg, ExifTool, Perl and all other programs itself, innermost first.

Entitlements (`packaging/macos/entitlements.plist`): apple-events (Photoshop and Lightroom Classic), plus allow-jit, allow-unsigned-executable-memory and disable-library-validation, which the Java runtime and the native libraries it unpacks at run time need. Nothing else.

## Status

- Unsigned build, bundle metadata, architecture check: **[TESTED]** on Apple silicon macOS with a Homebrew JDK 21 and the real FFmpeg 9.1, x265 4.4, ExifTool 13.68 and Perl 5.44.0, built from source (Apple M5 Ultra, macOS 27.2, 2026-12-28). The FFmpeg programs and Perl target macOS 14.0.
- Signing, notarization, stapling, `spctl`: **[UNTESTED]**, waiting for the owner's Developer ID certificate and notary profile.
- Release builds should use Temurin or Corretto 21; Compose warns about Homebrew's JDK.

## Trials for the owner

Use the signed, notarized dmg. Record the result of each step.

### A. Clean Apple silicon Mac (no developer tools, never ran Keylapse)

1. Download the dmg, open it, drag Keylapse to Applications, eject. Start it by double-click. Expected: no Gatekeeper block.
2. In Terminal: `spctl --assess --type execute --verbose=2 /Applications/Keylapse.app` says "accepted, source=Notarized Developer ID".
3. Open a folder of raw photos, choose the RawTherapee engine or, with Photoshop installed, the Adobe engine. Expected on first use of Adobe: a prompt "Keylapse wants to control Photoshop" with our description; allow it. Check System Settings > Privacy & Security > Automation.
4. Render a short sequence. Check the video file exists, opens and has the right frame count and size. The source folder must be unchanged.

### B. macOS 14

Repeat A on a Mac running macOS 14.

### Results

| Date | Mac and macOS | Step 1 | Step 2 | Step 3 | Step 4 | Notes |
|---|---|---|---|---|---|---|
|  | clean Apple silicon, macOS |  |  |  |  |  |
|  | macOS 14 |  |  |  |  |  |
