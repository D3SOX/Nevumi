<h1><img src="packaging/nevumi.svg" alt="" width="40" height="40" align="left">Nevumi</h1>

<p>
  <a href="https://github.com/D3SOX/Nevumi/releases/latest"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://nevumi.app/badges/github-dark.svg">
    <img src="https://nevumi.app/badges/github-light.svg" alt="Download Nevumi from GitHub Releases" width="158" height="52"></picture></a>&nbsp;
  <a href="https://fdroid.link/#https://nevumi.app/fdroid/repo?fingerprint=FDEBFCB9DD790730FE607ACB8340588A839C44D9EA5BA6671AB3FAB83952F94B"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://nevumi.app/badges/fdroid-dark.svg">
    <img src="https://nevumi.app/badges/fdroid-light.svg" alt="Add Nevumi&#x27;s F-Droid repository" width="158" height="52"></picture></a>&nbsp;
  <a href="https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22me.d3sox.nevumi%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2FD3SOX%2FNevumi%22%2C%22author%22%3A%22D3SOX%22%2C%22name%22%3A%22Nevumi%22%2C%22additionalSettings%22%3A%22%7B%5C%22includePrereleases%5C%22%3Afalse%7D%22%7D"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://nevumi.app/badges/obtainium-dark.svg">
    <img src="https://nevumi.app/badges/obtainium-light.svg" alt="Install Nevumi with Obtainium" width="158" height="52"></picture></a>&nbsp;
  <a href="#arch-linux"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://nevumi.app/badges/archlinux-dark.svg">
    <img src="https://nevumi.app/badges/archlinux-light.svg" alt="Add Nevumi&#x27;s Arch Linux repository" width="158" height="52"></picture></a>
</p>

Nevumi is a music player for Android, Linux, Windows and macOS, built with Kotlin and Compose. It plays local files and music from Navidrome and other Subsonic-compatible servers. It can also stream and download songs from YouTube Music, and from SoundCloud through your own [sc-gate-dl](https://github.com/D3SOX/sc-gate-dl) server.

I started it because I couldn't find a music player with all the features I wanted. Namida came closest, but I didn't like its license. Nevumi is an independent implementation with a Material You interface.

> [!WARNING]
> Nevumi is in alpha. Expect bugs and changes to features and file formats, and keep backups of your music files.

| Home | Now playing | Queue | Audio effects |
| --- | --- | --- | --- |
| <img src="packaging/screenshots/home.png" alt="Home with mixes and recent albums" width="220"> | <img src="packaging/screenshots/now-playing.png" alt="Now playing with artwork, waveform and playback controls" width="220"> | <img src="packaging/screenshots/queue.png" alt="Queue with played songs and Up next" width="220"> | <img src="packaging/screenshots/audio-effects.png" alt="Audio effects with headphone profiles and equalizer controls" width="220"> |

## Features

### Library

- **Local files.** Nevumi plays MP3, M4A, FLAC and WAV files and lists a song under each artist it credits. You can hide short files such as ringtones.
- **Playlists.** Create regular and smart playlists, import and export M3U files, sort playlists into folders and sync them with your music server.
- **Tag editing.** Edit tags and artwork of local files and of your Navidrome files over SFTP. If a song is in both places, Nevumi changes both copies. Look up metadata on MusicBrainz.
- **New releases.** Follow artists to see their releases on Home and get notified about new ones.

### Playback

- **Queue.** Songs you add to Up next play before the rest of the queue. Save queues and switch between them, or continue on another device through your music server.
- **Transitions.** Play albums without gaps, crossfade songs, or turn on Automix to blend them like a DJ, on the beat when their tempo fits.
- **Sound.** Use an equalizer with AutoEQ headphone profiles, ReplayGain, speed and pitch control, and bit-perfect output to USB DACs on Android 14 or newer.
- **Song radio.** Open a list of songs similar to any song to browse, play or save as a playlist. Nevumi finds them in your library on your device, from what you play together, your playlists, artists, genres and how the songs sound. If you use YouTube, you can let it add songs you don't have.
- **Lyrics.** Follow the current line under the album cover, or open the full lyrics. They come from tags, `.lrc` files and your music server, or [from online services](#online-lyrics) if you turn that on.
- **Player layouts.** Show the cover edge to edge, as a spinning disc or next to the full lyrics, and choose the buttons below the playback controls.
- **Visualizer.** Watch over 10,000 MilkDrop presets. On Android, they can also run behind Now playing.
- **Sleep timer.** Fade the music out after a set time, or stop at the end of the song.

### Servers and online sources

- **Offline music.** Download songs, albums and playlists from your server. Local and server copies of a song show up as one. You can limit the streaming bitrate for Wi-Fi and mobile data.
- **Server extras.** Play internet radio and podcasts, share music as links, and find similar artists, as far as your server supports them.
- **Tailscale.** Reach servers on your tailnet without the Tailscale app or a VPN. Headscale works too.
- **YouTube.** Search YouTube Music, stream or download songs and follow playlists. This is off by default, and your device contacts YouTube directly.
- **SoundCloud.** Search, stream and download songs and see your feed through your own [sc-gate-dl](https://github.com/D3SOX/sc-gate-dl) server.

### History and sync

- **Scrobbling.** Send plays to your music server, Last.fm or ListenBrainz, and import your history from Last.fm or ListenBrainz. The Last.fm import needs an API key from an account with Last.fm Pro.
- **Spotify history.** Add the plays from your Spotify data export to your listening history. Nevumi reads the file on your device.
- **Year in review.** Look back on a year of listening as an animated story and share it as images. Nevumi builds it on your device.
- **Device sync.** Pair devices with a QR code to sync playlists, favorites, ratings, history and saved queues.
- **Backup.** Export your settings and library data to one file and restore all or part of it. Backups never include music files, passwords or keys.

### Platform integration

- **Android.** Nevumi has a home screen widget, a quick settings tile and launcher shortcuts, and can resume when you connect headphones.
- **Desktop.** Nevumi works with the system's media controls and has keyboard shortcuts, drag and drop and an optional tray icon.

## Requirements

| Platform | Version | Architecture |
| --- | --- | --- |
| Android | 12 or newer | arm64, x86_64 |
| Linux | Arch Linux, or a distribution as recent as Ubuntu 22.04 or Debian 12 for the AppImage | x86_64 |
| Windows | 10 or newer | x86_64 |
| macOS | 13 or newer | Apple silicon |

Music servers need Subsonic API 1.13.0 or newer with token authentication. Nevumi is tested with Navidrome and gonic. Editing files over SFTP and syncing playlist covers only work with Navidrome.

The visualizer needs OpenGL 3.3 on desktops or OpenGL ES 3.0 on Android. To follow the music, it needs PulseAudio or PipeWire's PulseAudio service on Linux, version 2004 or newer on Windows 10, and macOS 14.2 or newer with the system audio recording permission. It only captures what Nevumi plays.

On Linux, saving passwords and keys needs a Secret Service provider such as KWallet or GNOME Keyring.

## Install

### Android

Add [Nevumi's F-Droid repository][fdroid-repository], [install with Obtainium][obtainium-install] or download the APK from [GitHub Releases][latest-release]. All three provide the same APK, so you can switch between them. Nevumi is not in the main F-Droid repository.

<details>
<summary>Add the F-Droid repository by QR code or URL</summary>

Scan this code in F-Droid:

<a href="https://fdroid.link/#https://nevumi.app/fdroid/repo?fingerprint=FDEBFCB9DD790730FE607ACB8340588A839C44D9EA5BA6671AB3FAB83952F94B"><picture>
  <source media="(prefers-color-scheme: dark)" srcset="packaging/fdroid-qr-dark.png">
  <img src="packaging/fdroid-qr-light.png" alt="QR code for Nevumi's F-Droid repository, with the Nevumi logo" width="280" height="280">
</picture></a>

Or paste this into the repository field:

```text
https://nevumi.app/fdroid/repo?fingerprint=FDEBFCB9DD790730FE607ACB8340588A839C44D9EA5BA6671AB3FAB83952F94B
```

</details>

### Arch Linux

Download the repository's signing key and show its fingerprint:

```sh
curl -fsSL -o nevumi.asc https://nevumi.app/nevumi.asc
gpg --show-keys --fingerprint nevumi.asc
```

It must match `5948 F17F 1611 CC2B 995B C612 1F0D 5421 26D5 14AB`. Then trust the key:

```sh
sudo pacman-key --add nevumi.asc
sudo pacman-key --lsign-key 5948F17F1611CC2B995BC6121F0D542126D514AB
```

Add the repository, unless pacman already has it, and install Nevumi:

```sh
sudo pacman-conf --repo-list | grep -qxF 'nevumi' ||
  printf '%s\n' '' '[nevumi]' 'SigLevel = Required DatabaseRequired' \
    'Server = https://nevumi.app/arch/$arch' |
  sudo tee -a /etc/pacman.conf >/dev/null

sudo pacman -Syu nevumi
```

### Other Linux distributions

Download the AppImage from [GitHub Releases][latest-release], make it executable and run it. If FUSE is unavailable, set `APPIMAGE_EXTRACT_AND_RUN=1`.

### Windows

Run the `.msi` installer from [GitHub Releases][latest-release], which needs no administrator rights. Or unpack the `.zip` archive and start `Nevumi.exe`.

The files are not signed yet, so Windows may show "Windows protected your PC". Choose **More info**, then **Run anyway**.

### macOS

Download the `.dmg` from [GitHub Releases][latest-release], open it and drag Nevumi to Applications.

Nevumi is not notarized by Apple yet, so macOS blocks the first launch. Open **System Settings**, go to **Privacy & Security** and choose **Open Anyway**.

## Online lyrics

Online lookups are off by default. When you turn them on, Nevumi sends the artist, title, album and length of songs without lyrics to [LRCLIB](https://lrclib.net) as they play. To only look up songs whose lyrics you open, turn off **Load lyrics automatically**.

You can also turn on NetEase Cloud Music, which gets the artist and title. Nevumi then searches both and uses NetEase's lyrics when they are timed more precisely. NetEase has no documented API for this, so lookups can stop working at any time.

## Development

See [DEVELOPMENT.md](DEVELOPMENT.md).

## License and credits

Nevumi is licensed under [AGPL-3.0-or-later](LICENSE). Namida inspired its features, but Nevumi contains none of Namida's code or assets.

- [projectM](https://github.com/projectM-visualizer/projectm) renders the MilkDrop presets, which come from its [original](https://github.com/projectM-visualizer/presets-milkdrop-original) and [Cream of the Crop](https://github.com/projectM-visualizer/presets-cream-of-the-crop) packs and keep their authors' notices. The visualizer window follows the approach of [Spotifast](https://github.com/crmne/spotifast).
- [mpv](https://mpv.io) and [FFmpeg](https://ffmpeg.org) play music on desktops.
- [NewPipe Extractor](https://github.com/TeamNewPipe/NewPipeExtractor) reads YouTube.
- [tsnet](https://tailscale.com/kb/1244/tsnet) connects to Tailscale. Nevumi builds it without log uploads.
- [AutoEQ](https://github.com/jaakkopasanen/AutoEq) provides the headphone profiles.
- [Simple Icons](https://simpleicons.org/) and [Roboto](https://github.com/googlefonts/roboto-classic) are used in the badges.

License notices for the bundled libraries ship with each package. [DEVELOPMENT.md](DEVELOPMENT.md#third-party-sources) explains how to get their exact sources.

[latest-release]: https://github.com/D3SOX/Nevumi/releases/latest
[fdroid-repository]: https://fdroid.link/#https://nevumi.app/fdroid/repo?fingerprint=FDEBFCB9DD790730FE607ACB8340588A839C44D9EA5BA6671AB3FAB83952F94B
[obtainium-install]: https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22me.d3sox.nevumi%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2FD3SOX%2FNevumi%22%2C%22author%22%3A%22D3SOX%22%2C%22name%22%3A%22Nevumi%22%2C%22additionalSettings%22%3A%22%7B%5C%22includePrereleases%5C%22%3Afalse%7D%22%7D
