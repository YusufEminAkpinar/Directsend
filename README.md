# DirectSend

DirectSend is an open-source Android file & folder transfer app with end-to-end encryption, local network auto-discovery, cross-network relay support, and raw `nc` (netcat) interoperability.

## Features

- **Local Wi-Fi Transfer**: Automatic peer discovery via NSD (`NsdDiscoveryManager`) with RSA key exchange, 4-digit Safety PIN verification, and chunked AES-256-GCM encryption.
- **Remote Transfer (Cross-Network)**:
  - **Live Direct Relay**: Real-time streaming through a lightweight Python relay (`relay.py`) using **CPace Curve25519 PAKE** so the encryption password never leaves your devices.
  - **Cloud Staging**: Temporary encrypted upload/download through the relay using a split channel + high-entropy staging key.
- **QR Code Pairing**: Scan transfer codes directly using CameraX + ML Kit.
- **Folder Transfers**: Streams directories cleanly using TAR packaging (`TarUtils`).
- **Advanced Netcat Mode**: Raw TCP stream mode for interoperability with standard `nc` CLI tools.

## Requirements

- Android Studio / Gradle (JDK 11+, Android `minSdk` 24, `compileSdk` / `targetSdk` 36)
- Python 3 (optional, only if self-hosting `relay.py`)

## Building the Android App

1. Clone the repository and open it in Android Studio (or build from the command line).
2. *(Optional)* Copy the properties from `local.properties.example` into your `local.properties` if you want to point to your own relay server or AdMob IDs.
   - If omitted, the build automatically falls back to Google's official test AdMob IDs and `127.0.0.1:47294`.
3. Build or run unit tests:
   ```bash
   ./gradlew test
   ./gradlew assembleDebug
   ```

## Self-Hosting the Relay Server

The remote relay server lives in [`relay.py`](relay.py) with configuration in [`relay.conf`](relay.conf) (default port `47294`):

```bash
python3 relay.py
```

Set `VPS_RELAY_IP` and `VPS_RELAY_PORT` in your `local.properties` to point the Android app at your relay instance.

## License

This project is licensed under the [MIT License](LICENSE).
