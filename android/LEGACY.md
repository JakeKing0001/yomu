# Android legacy compatibility (experimental)

The standard minSdk remains 26 (Android 8.0). The release script now publishes ARM 32-bit, ARM 64-bit, x86, x86_64 and universal APKs, all from the same commit. Use the existing release signing key if distributing an update to already installed copies.

## Build

From android/ with the project's required JDK, Android SDK and NDK installed:

```sh
./gradlew :app:assembleRelease -PyomuMinSdk=26
./gradlew :app:testReleaseUnitTest
./gradlew :app:lintRelease -PyomuMinSdk=24
./gradlew :app:assembleDebug -PyomuMinSdk=24
```

The last two commands are experimental for Android 7.0/7.1 (API 24/25), not a claim of support. The override applies to Android and Kotlin Multiplatform modules. Do not bypass manifest merger errors or dependency minSdk checks. If a dependency requires 26 or above, investigate a compatible version or implement a fallback first. The debug build has a different application ID and is not an update to the production app.

Standard release APKs are in app/build/outputs/apk/release/. Experimental debug APKs are in app/build/outputs/apk/debug/. Verify manifest minSdk and native libraries using Android SDK tools, then test install, launch, reader, extensions, downloads, storage, background jobs and settings on API 24, 25, 26 and a newer version, including ARM 32-bit where possible. The normal release updater does not offer API-26 builds to devices below API 26.

No Android build or device tests were run when preparing this patch. Do not publish experimental builds as compatible until verified.
