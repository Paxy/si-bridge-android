# SI Bridge — SPORTident Reader BT → MeOS over TCP

Android app that reads SI-Cards from a **SPORTident Reader BT** station over BLE and
forwards them to **MeOS** through its "online punch" TCP port. MeOS keeps running on a
laptop or Mini-PC; the phone is the only device at the readout point — no laptop, no
mains power, no USB cable.

```
Reader BT  --BLE-->  phone (this app)  --TCP-->  MeOS : port (default 10000)
```

<p align="center">
  <img src="docs/icon-512.png" width="140" alt="SI Bridge icon">
</p>

## Download

The installable, release-signed APK is attached to the latest
[release](../../releases/latest) — `si-bridge-1.0.5.apk`. Min Android 7.0 (API 24),
works on Android 14 (targetSdk 34). No Google Play services, no runtime dependencies.

## What it does

- Scans for and connects to `Reader BT <serial>` (BLE service `bd510001-…`) without
  pairing through the phone's Bluetooth settings.
- On card insert (`CardStateChange`) it requests a minimal readout (`0x1102`), decodes the
  card and converts it into a MeOS record: 15-byte header (Type 64, CodeNo = punch count,
  SICardNo) followed by 8 bytes per punch (`Code`, `Time` in 1/100 s of the day).
- Punch mapping: Start → 1, Finish → 2, Check → 3, Control → control code. Clear, reserves
  and undefined punches are dropped.
- Sends acoustic feedback to the station: `0x1110` 1 = OK (two short beeps),
  2 = error (four short beeps).
- Cards that could not be delivered stay in a local queue (`pending.txt`), survive an app
  restart, and are retried; the "Resend" button forces an immediate retry.
- "Test card" generates a synthetic card (start 10:00, controls 31/32/33,
  finish 10:37:12.5) so the MeOS side can be verified without a station.
- "Find MeOS" probes port 10000 across the phone's own /24 and fills in the address it finds.

The UI and all log messages are in English.

## MeOS setup

`SI settings → add station → in the port field enter the number` (default
`Port för TCP: 10000`) instead of a COM port. MeOS then opens a TCP server and waits for a
client. One port serves one client at a time: use one port per readout point.

## First run

1. Enter the MeOS IP and port → "Connect MeOS (TCP)".
2. "Scan for station" — scans for 20 s. If the station does not advertise, refresh it with
   a "Service/OFF" card (newer station type, purple sticker).
3. When the status shows `station: ready`, insert an SI-Card.
4. The log shows the card and the result of the transfer.

## Updates

The app asks GitHub for the latest release of this repository (once on start, and whenever
"Check for updates" is tapped). If a newer version exists the button turns into
"Update to vX.Y.Z" and the dialog offers the download or the release page.

The APK is opened in the browser, so the install itself is Android's normal "unknown source"
flow — the app deliberately does **not** request `REQUEST_INSTALL_PACKAGES` and never installs
anything by itself: an app that downloads and installs APKs is exactly the pattern Play Protect
flags as potentially harmful. Settings and the unsent-card queue survive the update (same
application id and signing key). No store, no telemetry, no account.

## Testing without MeOS

On a laptop on the same network:

```bash
python3 tools/fake_meos.py 10000
```

In the app: laptop IP, port 10000, "Connect MeOS", then "Test card". The server prints
the card and every punch with its time. If that matches, the wire format is correct.

## Build

Requirements: JDK 17, Android SDK (platform 34, build-tools 34). The Gradle wrapper is
included, so no local Gradle install is needed.

```bash
echo "sdk.dir=$ANDROID_HOME" > local.properties   # or set ANDROID_HOME
./gradlew testDebugUnitTest assembleDebug
```

Unit tests run on the JVM (no phone needed): Reader BT message decoder, `0xA101`
segmentation, MeOS record encoder, and an integration test that pushes a card through a
real TCP socket and parses it exactly like MeOS does.

### Building a signed release APK

Signing material is read from environment variables so nothing secret lives in the repo:

```bash
export SI_BRIDGE_KEYSTORE=/path/to/sibridge-release.jks
export SI_BRIDGE_KEYSTORE_PASSWORD='…'
export SI_BRIDGE_KEY_ALIAS=sibridge
export SI_BRIDGE_KEY_PASSWORD='…'
./gradlew assembleRelease
# -> app/build/outputs/apk/release/si-bridge-1.0.5.apk
```

Without those variables `assembleRelease` still builds, but the APK stays unsigned and
cannot be installed. The debug build uses the application id suffix `.debug`, so it can be
installed next to the release build.

## Icon

`tools/make_icon.py` generates the launcher icon, the adaptive foreground, the in-app
header logo and `docs/icon-512.png` from code (orienteering control flag on a pole +
Bluetooth rune).
Regenerate after tweaking it:

```bash
python3 -m pip install pillow
python3 tools/make_icon.py
```

## When the app crashes

An uncaught exception is appended to `files/crash.txt` and printed at the next start
(`PREVIOUS crash` in the log). Without adb: `Android/data/org.sibridge.reader/files`.
All UI updates go through the main thread (`log()` and `refreshStatus()` post themselves
when they are not on it), and the TCP worker survives an exception in its listeners, so a
failed send never becomes silent.

## Known limitations

- MeOS does not acknowledge anything (no ACK). "sent" means the bytes left the phone — hence
  the queue.
- MeOS accepts 2..192 punches per card; a card with a single punch is skipped (the log says why).
- MeOS reads the punch block with a single `recv()`: cards with ~180+ punches may be dropped.
- SIAC-only data (owner name, battery voltage, production data) is not carried on this path.
- Not implemented: station settings, downloading old sessions from the backup memory,
  printout mode.
- The station disconnects itself after ~10 h of inactivity; the app retries every 2.5 s until
  "Disconnect" is pressed.
- The phone must stay in the foreground (the screen is kept awake while the app runs). For
  serious production use a foreground service is the next step.

## Layout

```
app/src/main/java/org/sibridge/reader/
  ReaderProtocol.java     framing + reassembly of Reader BT BLE messages
  Card.java               card decoder (card_number, family, punches)
  MeosFrame.java          MeOS online-punch record encoder
  BleClient.java          BLE scanner/GATT client, write queue, feedback
  MeosSender.java         TCP client + queue + retry
  PendingStore.java       persistence of unsent cards
  MainActivity.java       UI (deliberately no AndroidX)
tools/fake_meos.py        fake MeOS server for testing
tools/make_icon.py        icon generator (Pillow)
```

## Legal

Unofficial, unaffiliated with SPORTident or the makers of MeOS. "SPORTident", "SI-Card",
"Reader BT" and "MeOS" are trademarks of their respective owners. The BLE protocol details
here were obtained by observing a station the author owns; use at your own risk.

Licensed under the MIT License — see [LICENSE](LICENSE).
