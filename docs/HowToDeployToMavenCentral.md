[Home](/README.md)

# How to Deploy kc-audio-bridge to Maven Central

This guide describes how to release and publish the `kc-audio-bridge` library to Maven Central via the [Sonatype Central Portal](https://central.sonatype.com/).

It is divided into three main parts:
1. **Initial One-Time Setup**: GPG key generation, keyserver distribution, Gradle credentials configuration, and namespace verification.
2. **Standard Release Workflow**: Steps to follow every time you want to publish a new version update.
3. **Checking the Online Maven Repository**: How to verify that your release is live.

---

## Part 1: Initial One-Time Setup

You only need to complete these steps once per machine / developer account.

### 1. GPG Key Setup

Maven Central requires all published artifacts (`.jar`, `.aar`, `.klib`, `.pom`, `.module`) to be cryptographically signed with PGP/GPG.

#### A. Install GPG (if not already installed)
On macOS with Homebrew:
```bash
brew install gnupg
```

#### B. Generate a Key Pair
```bash
gpg --generate-key
```
* Enter your full name: `First Last`
* Enter your email address: `myname@example.com`
* Choose a secure passphrase and remember it (this is your `signing.password`).

#### C. Find Your Key ID & Fingerprint
List your secret keys:
```bash
gpg --list-secret-keys --keyid-format SHORT
```
Example output:
```text
sec   ed25519/12345678 2026-01-01 [SC] [expires: 2029-01-01]
      ABCDEF1234567890ABCDEF123456789012345678
uid         [ultimate] Your Name <your-email@example.com>
```
* **Fingerprint (Full ID)**: The 40-character hex string (e.g. `ABCDEF1234567890ABCDEF123456789012345678`).
* **Short Key ID**: The last 8 characters of the fingerprint (e.g. `12345678`).

#### D. Publish Public Key to Keyservers
Publish your public key to a public keyserver so Maven Central can verify your signatures:
```bash
gpg --keyserver keyserver.ubuntu.com --send-keys <YOUR_40_CHAR_FINGERPRINT>
```
*(Optionally also send to `keys.openpgp.org`)*:
```bash
gpg --keyserver keys.openpgp.org --send-keys <YOUR_40_CHAR_FINGERPRINT>
```

#### E. Export Legacy Secret Keyring File
Gradle's signing plugin looks for a legacy keyring file (`secring.gpg`). Export your secret key:
```bash
mkdir -p ~/.gnupg
gpg --export-secret-keys <YOUR_8_CHAR_KEY_ID> > ~/.gnupg/secring.gpg
```
*(You will be prompted to enter your GPG passphrase to authorize the export).*

---

### 2. Configure Global Gradle Properties

Store your signing credentials in your global user Gradle properties file (never commit these into Git).

Edit `~/.gradle/gradle.properties`:
```properties
signing.keyId=<YOUR_8_CHAR_KEY_ID>
signing.password=<YOUR_GPG_PASSPHRASE>
signing.secretKeyRingFile=/Users/<username>/.gnupg/secring.gpg
```

---

### 3. Sonatype Central Portal & Namespace Verification

#### A. Create an Account
1. Go to [central.sonatype.com](https://central.sonatype.com/) and sign up or sign in.

#### B. Register and Verify Your Namespace (`com.softsynth`)
1. On the left sidebar, navigate to **Namespaces**.
2. Click **Add Namespace** and enter `com.softsynth`.
3. The portal will show an unverified namespace with a verification code string (e.g. `abcdef123`).
4. Log in to your DNS provider for `softsynth.com` (e.g. Cloudflare) and add a `TXT` record:
   * **Type**: `TXT`
   * **Name / Host**: `@` (represents `softsynth.com`)
   * **Content / Value**: `<VERIFICATION_CODE>` (e.g. `abcdef123`)
   * **TTL**: Auto / 5 minutes
5. Return to the Sonatype Portal and click **Verify Namespace**.
6. Once verified, the status will show as **Verified**. You are now authorized to publish under `com.softsynth.*`.

---

## Part 2: Standard Release Workflow (Subsequent Updates)

Follow these steps whenever you are releasing a new version of `kc-audio-bridge`.

### Step 1: Bump Version & Check Metadata

1. Open `audio-bridge/src/commonMain/kotlin/com/softsynth/audiobridge/AudioBridge.kt`.
2. Update the numbers in the `AudioBridgeVersion` object. Gradle reads the version from there:
   ```kotlin
   private const val MAJOR = 0
   private const val MINOR = 4
   private const val REVISION = 0
   ```
3. Verify that the POM metadata block (description, license, SCM, developer email) in `audio-bridge/build.gradle.kts` is up to date:
   ```kotlin
   pom {
       name.set("kc-audio-bridge")
       description.set("Cross-platform audio output for Kotlin/Compose apps on Android, Web, and Desktop")
       url.set("https://github.com/philburk/kc-audio-bridge")
       ...
   }
   ```

### Step 2: Clean & Publish to Local Maven Central Directory

Run Gradle to build all targets (Android AAR, Desktop JAR, WasmJS Klib, iOS Klibs), generate POMs, sources, Javadocs, and sign every artifact:

```bash
./gradlew :audio-bridge:clean :audio-bridge:publishAllPublicationsToMavenCentralLocalRepository
```

> **What this does:**
> It creates a staged Maven repository structure in `audio-bridge/build/repos/maven-central/` containing all publications and their cryptographic signatures (`.asc` files) alongside MD5/SHA checksums.

### Step 3: Package Artifacts into a ZIP Bundle

Bundle the local Maven repository into a ZIP file for upload.
*(Replace `0.4.0` with the actual version you are releasing).*

```bash
cd audio-bridge/build/repos/maven-central
zip -r ../../../../kc-audio-bridge-0.4.0.zip .
cd -
```

This creates `kc-audio-bridge-{version}.zip` in your project root directory.

### Step 4: Upload and Publish on Sonatype Central Portal

1. Log in to [central.sonatype.com](https://central.sonatype.com/).
2. On the left navigation menu, click **Deployments**.
3. Click **Create Deployment** (or **Publish Component**).
4. Enter a deployment name (e.g. `kc-audio-bridge-0.4.0`).
5. Choose or drag-and-drop your `kc-audio-bridge-0.4.0.zip` file.
6. Click **Upload**.
7. The portal will automatically inspect and validate:
   * POM metadata requirements (name, description, url, license, developer, SCM)
   * Javadoc and Sources JAR presence
   * GPG signatures against public keyservers
   * Checksums (`.md5`, `.sha1`, `.sha256`)
8. Click Refresh occasionally because the page may not refresh automatically!
9. When the status changes to **Validated** / **Ready**, click **Publish** (or **Drop** if you need to abort and fix an issue).

---

## Part 3: Checking the Online Maven Repository

After clicking **Publish**, your artifacts undergo final indexing and CDN synchronization.

### 1. Direct Canonical Repository (Fastest: ~15–30 minutes)
You can directly browse the raw Maven Central repository directory:
* **Directory Index**: [https://repo1.maven.org/maven2/com/softsynth/audio-bridge/](https://repo1.maven.org/maven2/com/softsynth/audio-bridge/)
* **Version Directory**: `https://repo1.maven.org/maven2/com/softsynth/audio-bridge/<VERSION>/`
* **POM File**: `https://repo1.maven.org/maven2/com/softsynth/audio-bridge/<VERSION>/audio-bridge-<VERSION>.pom`

### 2. Sonatype Central Portal Search (~30–60 minutes)
Search for the component on the portal:
* [https://central.sonatype.com/artifact/com.softsynth/audio-bridge](https://central.sonatype.com/artifact/com.softsynth/audio-bridge)

### 3. Public Maven Indexers (Up to a few hours)
Third-party search engines periodically crawl Maven Central:
* **Maven Central Search**: [https://search.maven.org/artifact/com.softsynth/audio-bridge](https://search.maven.org/artifact/com.softsynth/audio-bridge)
* **MvnRepository**: [https://mvnrepository.com/artifact/com.softsynth/audio-bridge](https://mvnrepository.com/artifact/com.softsynth/audio-bridge)

### 4. Testing Consumption in a Project
Once the files appear on `repo1.maven.org`, any Gradle project with `mavenCentral()` in its repositories can consume it:

```kotlin
// settings.gradle.kts or build.gradle.kts
repositories {
    mavenCentral()
}

// build.gradle.kts
commonMain.dependencies {
    implementation("com.softsynth:audio-bridge:0.4.0")
}
```

---

## Troubleshooting & Tips

* **Testing locally without uploading:**
  You can test the exact signed build in your local machine's Maven cache using:
  ```bash
  ./gradlew :audio-bridge:publishToMavenLocal
  ```
* **"did not find secret key for id" error:**
  Ensure `signing.keyId` in `~/.gradle/gradle.properties` contains the last 8 hexadecimal characters of your secret key (e.g. `12345678`), and that `~/.gnupg/secring.gpg` was exported with `gpg --export-secret-keys <KEY_ID> > ~/.gnupg/secring.gpg`.
* **"gpg: keyserver send failed" error:**
  Try an alternative keyserver:
  ```bash
  gpg --keyserver hkps://keyserver.ubuntu.com --send-keys <FINGERPRINT>
  gpg --keyserver hkps://keys.openpgp.org --send-keys <FINGERPRINT>
  ```
