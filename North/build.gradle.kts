version = 58

cloudstream {
    authors = listOf("sealinwater")
    description = "Nordic and Danish movies and series for CloudStream via NordicBytes. Requires a NordicBytes account and UNIT3D API key (apply at nordicbytes.org/application, then copy your token from Profile -> Settings -> API Key into North settings). Supports seekable MKV/MP4 streaming, VLC and external players, audio sync offset, Chromecast stereo audio, intro skipping, and Stealth Ghost Proxy."
    iconUrl = "https://raw.githubusercontent.com/sealinwater/north/builds/icon.png"
    language = "da"
    tvTypes = listOf("Movie", "TvSeries", "Anime", "Documentary")
    status = 1
}

android {
    buildFeatures {
        buildConfig = true
    }
}
