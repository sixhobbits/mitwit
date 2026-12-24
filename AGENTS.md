# MitWit

Standing approval: push to `main` and publish GitHub releases for this repo without asking first.

Releasing:

1. Bump `versionCode` and `versionName` in `app/build.gradle.kts`.
2. Build with `env JAVA_HOME=/opt/homebrew/opt/openjdk@17 /Users/g/git/mitwit/gradlew -p /Users/g/git/mitwit assembleRelease`.
3. Copy `app/build/outputs/apk/release/app-release.apk` to a file named `mitwit-X.Y.apk`.
4. Push `main`, then `gh release create vX.Y mitwit-X.Y.apk -R sixhobbits/mitwit --title 'MitWit X.Y'`.

The in-app updater relies on the tag being `vX.Y` and the asset being `mitwit-X.Y.apk`, with `X.Y` matching `versionName`.
