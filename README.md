# North

CloudStream 3 extension for Nordic and Danish movies, series, and documentaries via NordicBytes.

## Requirements

North connects to the private NordicBytes tracker (`nordicbytes.org`). You need an active account and a personal UNIT3D API token.

### Getting an account and API key

1. **Apply at [nordicbytes.org/application](https://nordicbytes.org/application)**
   - Your application text and experience level are public to members for vouching. Do not include your real name, address, or other personal information.
   - Your email address and tracker proofs are only visible to staff.
   - Include at least 2 tracker proof screenshots (Screenshot URL + Profile URL) showing your username, ratio, and upload/download stats. Applications without proofs are rejected.
2. **Copy your API token**
   - Log in at [nordicbytes.org/login](https://nordicbytes.org/login).
   - Open **Profile -> Settings -> API Key / Security** and copy your UNIT3D API token.
3. **Configure in CloudStream**
   - Go to **Settings -> Extensions -> North** (gear icon).
   - Paste your token into **NordicBytes API Key** and tap **Save & Restart**.
   - Alternatively, enter `apikey:YOUR_TOKEN` directly in the CloudStream search bar.

## Installation

- **Shortcode (`py.md`):** `!north` or `!pwahR`
- **Repository URL:**
  ```text
  https://raw.githubusercontent.com/sealinwater/north/builds/repo.json
  ```
- **Direct install link:**
  ```text
  cloudstreamrepo://raw.githubusercontent.com/sealinwater/north/builds/repo.json
  ```
- **Direct plugin download:**
  ```text
  https://raw.githubusercontent.com/sealinwater/north/builds/North.cs3
  ```

## Features

- Seekable MKV and MP4 torrent playback through TorrServer
- Real-time Chromecast stereo AAC audio downmix for surround tracks
- Intro, recap, and credits skip markers (TheIntroDB and IntroDB)
- Automatic Danish, Nordic, and English subtitle lookup
- Stealth Ghost Proxy (0 B download reporting, hidden from tracker peer lists)
- Optional qBittorrent WebUI and webhook forwarding for 48h auto-seeding

## Building from source

```bash
./gradlew :North:make
```

The compiled plugin is written to `North/build/North.cs3`.
