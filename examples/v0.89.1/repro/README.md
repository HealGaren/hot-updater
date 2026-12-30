# Android: the first OTA after a Play install downloads every other density

Google Play splits an App Bundle by screen density (on by default), so a device
only has the images of its own density. An OTA manifest lists every density. On
the first OTA after a store install, Hot Updater cannot find the other
densities in the installed APKs and downloads them all, even when only
JavaScript changed.

`AndroidBuiltInAssetResolver.resolveLocator` in `BuiltInAssetResolver.kt`:

    context.resources.getValueForDensity(resourceId, density, value, true)
    val actualDensity = if (value.density == TypedValue.DENSITY_DEFAULT) 160 else value.density
    if (actualDensity != density) return null

The check itself is right: with the split installed, Android answers with the
closest density it has, which is a different image. The file is not on the
device. iOS is not covered here.

## Result

hot-updater `506c1818`, `examples/v0.89.1` (React Native 0.89.1), API 36 arm64
emulator at 420 dpi. 40 images x 5 densities (@1x @1.5x @2x @3x @4x), one
JS-only OTA of 202 files, the same OTA for all three installs. The manifest
(41,215 bytes) is not counted.

    install                          files   bytes        what
    AAB, default (density split)     161     28,481,796   160 PNGs + JS bundle
    AAB, universal APK               1       528,716      JS bundle
    AAB, density split off           1       528,716      JS bundle

Split install, by folder: drawable-mdpi 40 files / 1,206,920 bytes, hdpi
40 / 2,709,520, xhdpi 40 / 4,812,120, xxxhdpi 40 / 19,224,520. Nothing from
xxhdpi, the density Play installed.

- The next OTA downloads 1 file (a 167-byte patch), so this is a first-OTA cost.
- With small images (`generate-images.mjs 40 24`) the client picks
  `bundle.tar.br` instead: 1 file, 2,772,696 bytes, still every density. Compare
  bytes, not only the number of files.
- Turning the split off moves the same bytes into the store download: the
  installed APKs grow from 40,630,090 to 68,727,435 bytes.

## Requirements

Node 24.22.1, pnpm (Corepack), JDK 17, Android SDK (platform 37, build-tools
37.0.0, NDK 28.2.13676358), and
[bundletool](https://github.com/google/bundletool/releases) 1.18.3. No cloud
account: storage is the repository's own local S3 server
(`e2e/local/s3-server.ts`) behind a proxy that logs each request, and the API
is `examples-server/hono-kysely-pglite`.

    export ANDROID_HOME=$HOME/Library/Android/sdk
    export PATH=$ANDROID_HOME/platform-tools:$PATH
    export BUNDLETOOL=/path/to/bundletool-all-1.18.3.jar

Connect exactly one arm64 emulator or device that is not mdpi-only, for example
a 420 dpi Pixel AVD.

## Steps

1. Clone this branch, install and build the packages.

       git clone --filter=blob:none --depth 1 --branch repro/density-split https://github.com/HealGaren/hot-updater.git
       cd hot-updater
       pnpm install --no-frozen-lockfile \
         --filter '@examples/react-native-v89...' \
         --filter '@examples-server/hono-kysely-pglite...' \
         --filter '@hot-updater/aws...' --filter '@hot-updater/standalone...' \
         --filter '@hot-updater/root'
       pnpm exec nx run-many --target=build --parallel=3 --projects=hot-updater,@hot-updater/bare,@hot-updater/react-native,@hot-updater/aws,@hot-updater/standalone,@hot-updater/server,@hot-updater/supabase,@hot-updater/test-utils
       cd examples/v0.89.1

2. Generate the images, and start the local server in another terminal. It
   writes `.env.hotupdater`, which the app build reads, so start it first.

       node repro/generate-images.mjs 40 100
       node repro/server.mjs

3. Build the App Bundle twice: as is, and with the density split off.

       mkdir -p repro/out
       cd android
       ./gradlew --no-daemon :app:bundleRelease -PreactNativeArchitectures=arm64-v8a -Pkotlin.compiler.execution.strategy=in-process "-Dorg.gradle.jvmargs=-Xmx2048m -XX:MaxMetaspaceSize=1g"
       cp app/build/outputs/bundle/release/app-release.aab ../repro/out/default.aab
       ./gradlew --no-daemon :app:bundleRelease -PreactNativeArchitectures=arm64-v8a -Pkotlin.compiler.execution.strategy=in-process -PdensitySplit=false "-Dorg.gradle.jvmargs=-Xmx2048m -XX:MaxMetaspaceSize=1g"
       cp app/build/outputs/bundle/release/app-release.aab ../repro/out/density-split-off.aab
       cd ..

4. Make the APK sets Play would serve to this device, and a universal APK.

       KS="--ks=android/app/debug.keystore --ks-pass=pass:android --ks-key-alias=androiddebugkey --key-pass=pass:android"
       java -jar $BUNDLETOOL build-apks $KS --connected-device --bundle=repro/out/default.aab --output=repro/out/split.apks
       java -jar $BUNDLETOOL build-apks $KS --mode=universal --bundle=repro/out/default.aab --output=repro/out/universal.apks
       java -jar $BUNDLETOOL build-apks $KS --connected-device --bundle=repro/out/density-split-off.aab --output=repro/out/density-split-off.apks

   (In zsh, write `${=KS}`.)

5. Change only JavaScript and deploy it, after both builds: a build ignores
   OTAs older than itself.

       perl -pi -e 's/JS_LABEL = "BUILT-IN"/JS_LABEL = "OTA 1"/' App.tsx
       node node_modules/hot-updater/dist/index.mjs deploy -p android -t 1.0

6. Measure. Each run uninstalls the app, installs the APK set, launches it,
   waits for the download, relaunches, and prints what the app fetched. Expect
   `"running": "JS: OTA 1"`.

       node repro/measure.mjs split repro/out/split.apks
       node repro/measure.mjs universal repro/out/universal.apks
       node repro/measure.mjs density-split-off repro/out/density-split-off.apks

The raw request log of the last run is `repro/.run/requests.ndjson`.

Two changes in this branch only make the example runnable: `MainApplication.kt`
did not pass `HotUpdater.getJSBundleFile()`, so a downloaded OTA never ran on
Android, and the release manifest now allows cleartext HTTP to the local server.
