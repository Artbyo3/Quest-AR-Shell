# Meta Horizon Store Submission Checklist

This checklist covers packaging, signing, and Meta Data Use Checkup submission for **Horizon Spatial Client** (`quest-shell/`).

---

## 1. Change Application ID & Generate a Release Keystore
Before your first Store upload:
1. Choose a unique permanent package ID (for example `com.yourstudio.horizonspatial`) and update `namespace` / `applicationId` in `quest-shell/app/build.gradle.kts` (and adjust package references if changing `namespace`, or only change `applicationId` while keeping internal Kotlin packages).
2. Generate your upload keystore (keep this file backed up safely—Meta requires the same signing key for all future updates):
   ```powershell
   keytool -genkey -v -keystore quest-shell\release.jks -keyalg RSA -keysize 2048 -validity 10000 -alias horizonspatial
   ```
3. Create `quest-shell/keystore.properties` (do NOT commit this file to git):
   ```properties
   storeFile=release.jks
   storePassword=YOUR_STORE_PASSWORD
   keyAlias=horizonspatial
   keyPassword=YOUR_KEY_PASSWORD
   ```
4. Build the signed Store APK:
   ```powershell
   cd quest-shell
   .\gradlew.bat assembleRelease
   ```
   Output APK: `quest-shell\app\build\outputs\apk\release\app-release.apk`.

---

## 2. Meta Horizon Developer Dashboard & VRC Prep
- **Privacy Policy URL:** Host `PRIVACY_POLICY.md` publicly (e.g., GitHub Pages or your website) and paste the HTTPS URL into **Data Use Checkup**.
- **Data Use Checkup Mapping:**
  - Select local-only / non-uploaded processing for Spatial Data (`USE_SCENE`, `USE_ANCHOR_API`), Microphone (`RECORD_AUDIO`), Hand/Body/Eye/Face Tracking, and Camera (`HEADSET_CAMERA`), matching `PRIVACY_POLICY.md`.
  - Note: Every permission declared in `AndroidManifest.xml` has an active, user-visible feature inside the standalone **Horizon Spatial Client** panel (`Sensors & Room` + `Connect PC` tabs). Note that Meta Store reviewers typically test the standalone Quest app with and without the companion PC; provide a brief reviewer note + downloadable Windows PC Companion link or demo instructions so reviewers can verify both standalone diagnostics and PC pairing.
- **No APK Auto-Updater:** Store builds must only be updated through Meta Horizon Store Release Channels (`ALPHA`, `BETA`, `RC`, `LIVE`). Do not bundle `REQUEST_INSTALL_PACKAGES` or external APK installers.
- **Store Media Assets:** Capture 16:9 landscape screenshots (2560×1440), square/landscape/portrait cover art, VR hero image, and a 30–60s Passthrough Mixed Reality trailer showing the standalone pairing panel, wireless Windows Virtual Desktop + mic, and 3D spatial workspace.
