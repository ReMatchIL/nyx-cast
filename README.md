# Nyx Cast

Cast from Android to the Apple TV — our own receiver, no Google Cast licence needed.
**YHirsh × Nyx**

## Pieces

| Part | Where | Status |
|---|---|---|
| Apple TV receiver (Swift, AVKit) | `tvos/` | v0.2 — receives casts on port 7788 (`POST /play {"url"}`, `/stop`, `GET /`), Bonjour `_nyxcast._tcp` |
| Android sender (Share menu + external player) | `android/` | v0.3 — finds the TV over Bonjour, casts shared links, Stop button |
| NAS helper (transcode MKV/x265 → HLS via the Stremio server) | NAS | planned |

## How a build reaches the TV

1. Push a tag `vX.Y` → GitHub Actions builds `NyxCast.ipa` on a Mac, **unsigned**.
2. The IPA lands on the tag's Release (and as a run artifact). Manual runs: Actions → Build → Run workflow.
3. Signulous → **Upload & Sign App** → pick the IPA (or paste its URL) → install on the Apple TV.

No Xcode needed locally: the project is generated on CI from `tvos/project.yml` with XcodeGen.
