# Release workflow

Release builds are minified and signed with the Carom release key. `benchmarkRelease` and `nonMinifiedRelease` use the debug key for local tests; they are not distribution variants.

## Signing setup

Release signing is wired in `app/build.gradle.kts`. Local builds read the gitignored file `android/keystore.properties`:

```properties
storeFile=/Users/<user>/keystores/carom-release.jks
storePassword=<password>
keyAlias=carom
keyPassword=<password>
```

CI reads the same values from `CAROM_KEYSTORE_PATH`, `CAROM_KEYSTORE_PASSWORD`, `CAROM_KEY_ALIAS` and `CAROM_KEY_PASSWORD`, populated by `.github/workflows/release.yml` from these repository secrets:

- `RELEASE_KEYSTORE_BASE64` (`base64 -i carom-release.jks`)
- `RELEASE_KEYSTORE_PASSWORD`
- `RELEASE_KEY_ALIAS`
- `RELEASE_KEY_PASSWORD`

`keystore.properties`, `*.jks` and `*.keystore` must stay uncommitted. Keep a backup of the keystore and its password outside this machine: a lost key means users cannot upgrade in place. Without a release keystore, Gradle falls back to the debug key so contributor and CI release builds stay installable; a public release must always be verified as release-signed.

Expected release certificate:

```text
CN=Carom Release, O=Tajchert, C=PL
SHA-256: da44b2efba8cc35ee2f6e165ca3619d6b6fba1b3cd20a66da09fd58099cae279
```

## Prepare a release

1. Review [security and backup defaults](SECURITY_DEFAULTS.md).
2. Bump `versionCode` and `versionName` in `app/build.gradle.kts`. Carom versions the whole project together, so also set the same version in `hub/package.json` (then `npm install --package-lock-only`) and `MARKETING_VERSION` in `macos/App/project.yml` (then `xcodegen generate`).
3. Add a `## [X.Y.Z] - YYYY-MM-DD` section to `CHANGELOG.md` at the repository root. It becomes the GitHub release notes.
4. Run [verification](TESTING.md#commands), relevant device tests, and screenshot checks. Regenerate reviewed Baseline Profiles when startup/common paths change.
5. Build and verify the signed APK locally:

   ```bash
   ./gradlew :app:assembleRelease
   APKSIGNER=$(find "$ANDROID_HOME/build-tools" -name apksigner -type f | sort -V | tail -n1)
   "$APKSIGNER" verify --print-certs app/build/outputs/apk/release/app-release.apk
   ```

   The certificate DN and SHA-256 must match the values above.
6. Commit, then tag and push: `git tag v<version> && git push origin v<version>`.

The tag runs `.github/workflows/release.yml` in three jobs, each waiting for the one before:

1. A check that the tag matches all the versions (including the committed Xcode project), then the Hub typecheck and tests and the protocol tests.
2. On a `macos-26` runner: CaromKit and Mac app tests, then the universal Mac app.
3. Android unit tests, the signed APK, certificate verification, checksums, and a GitHub Release titled `Carom <version>` with `carom-android-<version>.apk`, `Carom-<version>-macos.zip`, their `.sha256` files, and the changelog section plus install steps as notes.

Pushing the same tag again replaces the assets and notes. **Run workflow** on the Actions tab performs a dry run that only uploads workflow artifacts.

The Mac app is ad-hoc signed and not notarized, unless all of these secrets are set; then it is signed with the Developer ID certificate, notarized and stapled. Setting only some of them fails the job.

- `MACOS_CERT_P12_BASE64`, `MACOS_CERT_PASSWORD`, `APPLE_TEAM_ID`
- `NOTARY_KEY_ID`, `NOTARY_ISSUER_ID`, `NOTARY_KEY_P8_BASE64`

## Update the Homebrew cask

This step is manual, and required: until it is done, `brew install --cask tajchert/tap/carom` (which the release notes and README tell users to run) installs the previous version. As soon as the release is published, update `Casks/carom.rb` in [tajchert/homebrew-tap](https://github.com/tajchert/homebrew-tap): set `version` and `sha256` (from the zip's `.sha256` asset) and push.

## Retain artifacts

Retain the exact distributed artifact, version, source commit, and signing-certificate identity. The release workflow uploads the R8 mapping (`carom-android-<version>-mapping.txt`) as a workflow artifact for 90 days; archive it with the version for crash retracing.

## Check the distributed build

Test the signed, optimized build rather than relying on debug behavior. Check startup, setup and pairing against a real Hub, sending and receiving, revocation, persisted settings and process restart. Verify upgrades from the previous shipped version and database restore where supported. Check the minimum/target API, large fonts, RTL, accessibility, and adaptive windows for your product.

Publish App Link associations with the certificate that signs the installed distribution. Keep physical-device performance checks separate from emulator functional journeys. Use the distribution channel's internal test track before broader rollout, and record what was tested with the release.
