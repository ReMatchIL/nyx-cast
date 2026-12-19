# Nyx Cast

Cast from Android to the Apple TV — our own receiver, no Google Cast licence needed.
**YHirsh × Nyx**

## Pieces

| Part | Where | Status |
|---|---|---|
| Apple TV receiver (Swift, AVKit) | `tvos/` | v0.5 — screen mirror with sound on TCP 7789 (H.264 → AVSampleBufferDisplayLayer, PCM → AVAudioEngine, video delayed to match) + receives casts on port 7788 (`POST /play {"url"}`, `/stop`, `GET /`), Bonjour `_nyxcast._tcp` |
| Android sender (Share menu + external player) | `android/` | v0.6 — casts, mirrors with sound, and an Apple TV Remote screen (own launcher icon "TV Remote") |
| Apple TV remote service (pyatv: AirPlay + Companion) | `nas/atv-remote/` → NAS `:7790` | v0.6 — pairing by TV PIN issues the phone's token; keys, volume, power, keyboard, apps |
| NAS helper (transcode MKV/x265 → HLS via the Stremio server) | NAS | planned |

## How a build reaches the TV

1. Push a tag `vX.Y` → GitHub Actions builds `NyxCast.ipa` on a Mac, **unsigned**.
2. The IPA lands on the tag's Release (and as a run artifact). Manual runs: Actions → Build → Run workflow.
3. Signulous → **Upload & Sign App** → paste `https://rematchil.github.io/nyx-cast/NyxCast.ipa` → install on the Apple TV.
4. Phone: open `https://rematchil.github.io/nyx-cast/NyxCast.apk` (or the page `https://rematchil.github.io/nyx-cast/`).

No Xcode needed locally: the project is generated on CI from `tvos/project.yml` with XcodeGen.
