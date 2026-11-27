# TV Remote (Pixel)

A phone remote for the Xiaomi Fire TV that runs the launcher in `../launcher`, with a Now Playing card for
supervising YouTube from anywhere. Only the phone and the TV are involved: no laptop or server.

## How it reaches the TV

| What | Path | Needs |
|---|---|---|
| D-pad, OK, Back, Home, Play/Pause, power, volume, mute | Amazon's own Fire TV remote service on the TV (HTTPS 8080, PIN pairing, started through DIAL on 8009) | Nothing on the TV; works with ADB off |
| Now Playing, Pause/Resume, Warn, Play something else, Stop | The launcher's `CompanionServer` (HTTP 8765), bound to the TV's Tailscale address only and answering only the paired phone | The launcher with `NowPlayingService` allowed once, Tailscale on both devices |

The app prefers the home Wi-Fi address when it answers and falls back to the Tailscale address, re-deciding when the
phone's network changes or a press fails. Held directions are repeated single presses (220 ms), so lifting your
finger, leaving the app or losing the network stops them within one step.

**Watch here** opens the same video on the phone at the TV's position. YouTube's TV app doesn't share the video's
link, so the phone searches YouTube for the exact title and channel.

## Tested on the real devices (2026-11-27)

Xiaomi Fire TV AFTNE4E43F (Fire OS 8.1.8.5) and a Pixel 7 (Android 17), with ADB off on the TV for the remote tests.

| Test | Home Wi-Fi | Tailscale over mobile data |
|---|---|---|
| Pairing (PIN once, then reopening goes straight to the remote) | ✅ | ✅ (same pairing works on both addresses) |
| D-pad, OK, Back, Home, Play/Pause, TV awake | ✅ | ✅ after the speed fixes (reused connection, service kept awake); round trip ~240 ms |
| Now Playing: title, channel, playing/paused | ✅ | ✅ |
| Thumbnail (found on YouTube by title + channel; the TV shares none) | ✅ | ✅ |
| TV in standby 2 min, press Home | ✅ woke the TV | ✅ woke the TV |
| TV restart, then remote + Now Playing with no re-pairing | — | ✅ (launcher turns Tailscale back on) |
| Red power button (off, and on again from standby), volume up/down (tap and hold), mute — added 2026-11-28 | ✅ | |
| Pixel moves Wi-Fi ↔ mobile data with the app open | ✅ switches between Home Wi-Fi and Tailscale (after a fix: with Tailscale on, Android's default network is the VPN, so Wi-Fi is watched directly) | |

Not yet confirmed by hand: Pause/Resume, Warn, Play something else and Watch here from the card; a held direction stopping when Wi-Fi drops mid-hold; waking after a long (overnight) standby.

## Build

```bash
../launcher/gradlew -p . assembleRelease
```

The APK is `app/build/outputs/apk/release/app-release.apk`, signed with this computer's debug key.

Protocol code credits: see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
