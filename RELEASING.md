# Releasing HenkerDPI Lite (Mac, Android, iPhone)

A version goes out only when both parts below are done. Windows has its own workflow and is not
covered here.

## 1. The command

```bash
.venv/bin/python tools/release_check.py
```

It takes about a minute and must end with exit code 0. `NOT RUN` is not a pass: something it needs
is missing.

It needs a line that really blocks sites (a Turkish home or mobile line, no other VPN), Docker, one
Android phone or emulator, Xcode with XcodeGen, JDK 17, the Android SDK and `uvx`. The packages to
publish have to be in `dist/`, built after the last change.

| Area | What has to hold |
|---|---|
| Rights | The apps ask for the listed permissions and nothing else; other apps can open only the main screen |
| Code | No switched-off certificate check, no text run as code, no listener other devices can reach, no server that is not on the list |
| Secrets | No key or token in the files or the git history |
| Dependencies | No known flaw in the packages we ship |
| Certificates | Expired, wrong-name, self-signed and untrusted ones are refused through the app, on all three |
| TLS | The app and the site still agree on TLS 1.3, and the handshake arrives byte for byte |
| DNS | Phones: every question is answered inside the tunnel over an encrypted connection; an answer about another name is not stored |
| Hostile input | Hundreds of thousands of broken packets, names and handshakes do not stop the app |
| Refusals | A server or a line that answers with a reset, silence, an alert or a hang-up is retried correctly |
| Sites | `tools/release_sites.txt`: blocked ones open, banks and e-Devlet keep working |
| Load | 20 MB down, an upload, 40 connections at once, a call packet, Wi-Fi off and on |

When a user reports a broken site, add it to `tools/release_sites.txt`. When a flaw is found, add the
test that shows it before fixing it.

## 2. By hand, on real devices

No emulator can stand in for these. Do them on an iPhone, an iPad and an Android phone, on the
build that will be published, and write the date and the device next to each in the release notes.

- [ ] Install over the previous version; the app still starts, and the settings are kept
- [ ] Discord: text loads, a **voice call lasts five minutes**, and so does a video call
- [ ] A bank app and e-Devlet: signing in works with the bypass on
- [ ] Wi-Fi to mobile data and back, during a call and during a download
- [ ] Aeroplane mode on and off; phone locked for an hour: still connected
- [ ] Phone restarted: off until switched on. On Android with *Always-on VPN*: connected by itself
- [ ] Settings, while switched on: a method, a DNS service, chosen sites, both looks; on Android an app kept outside
- [ ] Log: sites appear as they are opened, search and filters work, and it is empty after switching off and on
- [ ] Switched off: the VPN sign disappears and the internet works
- [ ] One day of normal use: battery share in Settings looks reasonable
- [ ] Mac: quit the app, then Settings > Network > Proxies looks as it did before

## 3. Publishing

- **Android:** build with the release key (`HENKERDPI_KEYSTORE*`, see README). Lose that key and no
  installed copy can ever be updated, so keep a copy somewhere safe.
- **iPhone:** raise `CURRENT_PROJECT_VERSION` in `ios/Config.xcconfig` for every upload. TestFlight
  first, the App Store after part 2.
- **Links:** the README may link to a release page, never straight to an `.apk`, `.exe` or `.dmg` file.
  GitHub does not allow direct executable links in a README.
- **All:** the version comes from `APP_VERSION` in `config.py`; publish the SHA-256 of each file.

## 4. The stores

The texts and images are ready in Turkish and English, in the layout fastlane reads:
`android/fastlane/metadata/android` for Google Play, `ios/fastlane` for the App Store. The privacy
policy both stores ask for is `docs/privacy.html`. The iPhone and iPad images come from the simulator,
where the tunnel cannot run, so the time and the counter on them are sample values.

Neither store would accept the app as it is. Rules read on 24 December 2026:

- [ ] **App Store:** VPN apps are taken only from a developer account enrolled as an **organization**
      ([guideline 5.4](https://developer.apple.com/app-store/review/guidelines/#vpn-apps)).
- [ ] **App Store:** a screen before the first use has to say what data is used and why (same guideline).
      The app has no such screen yet.
- [ ] **App Store:** where a country asks for a VPN licence, it goes into the review notes. Check this for
      every country before choosing it.
- [ ] **Google Play:** new apps have to target Android 16 (`targetSdk = 36`); this one targets 35
      ([target API level](https://support.google.com/googleplay/android-developer/answer/11926878)).
- [ ] **Google Play:** upload an app bundle (`./gradlew bundleRelease`), not the APK.
- [ ] **Google Play:** fill in the VpnService declaration, with a short video of the app in use
      ([VpnService policy](https://support.google.com/googleplay/android-developer/answer/12564964)). The policy
      asks for encryption up to the end of the tunnel and is written for VPNs with a server. Ours ends
      inside the phone, so a refusal is possible.
- [ ] **Google Play:** a personal account opened after 13 November 2023 needs a closed test with 12 people for
      14 days first ([testing rules](https://support.google.com/googleplay/android-developer/answer/14151465)).
