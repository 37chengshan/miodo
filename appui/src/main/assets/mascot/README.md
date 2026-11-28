# Mascot Assets (`assets/mascot/`)

## Character Mapping

App name is **喵办 / Miodo**; the four companion characters keep identical names in both Chinese and English (`MascotCharacter` in `Mascot.kt`):

| Asset Directory | Character Name |
| --- | --- |
| `miodo/` | **Momo** (default) |
| `usagi/` | **Berry** |
| `kitsu/` | **Maple** |
| `kuma/` | **Cocoa** |

## `still.png` Provenance & Regeneration

Each character folder ships a `320x320` RGBA `still.png` used as the immediate frame-0 static fallback (during cold start before `MediaCodec` decodes the first frame, under Reduce Motion, and under JVM Robolectric tests where hardware/software `MediaCodec` is unavailable).

Every `still.png` is extracted directly from **frame 0** of the corresponding `<character>/idle.mp4`.
The packed MP4 clips use `StackedAlpha` (`MascotClip.kt`):
- Top `320x320` (`x=0, y=0`): premultiplied RGB
- Middle `16px` (`y=320..335`): black separator gap
- Bottom `320x320` (`x=0, y=336`): full-range BT.601 luma alpha mask

Whenever `idle.mp4` is replaced or updated, regenerate all four `still.png` files from the repo root with:

```bash
for c in miodo usagi kitsu kuma; do
  ffmpeg -y -i "appui/src/main/assets/mascot/$c/idle.mp4" \
    -filter_complex "[0:v]crop=320:320:0:0,format=rgba[rgb];[0:v]crop=320:320:0:336,format=gray[a];[rgb][a]alphamerge,unpremultiply=inplace=1" \
    -frames:v 1 "appui/src/main/assets/mascot/$c/still.png"
done
```
