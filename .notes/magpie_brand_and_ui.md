# Magpie: look and screens

## What

The app got its own look (a magpie: blue-black, white, a teal sheen) and a new layout for every screen. Downloading,
encoding, storage, backup files and the WhatsApp provider work as before; only wording changed in the view models.

| Screen | Now |
| --- | --- |
| Home | A shelf per pack with big stickers; New pack and Import pack on top; "Make a sticker" (Paste link, Video, Photo + sound) pinned at the bottom |
| Pack page (new) | All stickers in a grid; Share as a file, Name and publisher, Delete; the WhatsApp button at the bottom |
| Empty home | The bird, three steps (reel, Share, Magpie), Import, the same bottom row |
| Editor, Photo + sound, Pick a part | One frame: picture fixed on top, crop shapes beside it, settings scroll below, main button fixed at the bottom |
| Settings | Your stickers, Backup and storage, Updates, About, Troubleshooting |

## How

- `Theme.kt`: every token. `Palette` (colours), typography, shapes, `object Magpie` (spacing, touch size, the two tile shapes).
- `Controls.kt`: the shared controls (`ScreenBar`, `MainButton`, `SideButton`, `ActionTile`, `ToggleTile`, `Segments`, `SwitchRow` ...).
- `MakeScreen.kt`: `MakeLayout` (the frame; two panes when the phone lies on its side), `SaveBar`, `PackSheet`, `CopiesSwitch`, `Fold`.
- `StickerTile.kt`, `StickerActions.kt`, `CreateDock.kt`, `LibraryScreen.kt`, `PackScreen.kt`: home and pack page.
- `StickerActions` is one holder per screen: the pencil opens the editor when the source is stored, else the sheet that says what is possible.

### Colours

| Token | Value | Job |
| --- | --- | --- |
| Ground | `#0D1117` | page, system bars, launch screen |
| Lowest / Low / Container / High / Highest | `#080B10` `#131A23` `#18212C` `#202B38` `#2A3746` | surfaces, one hue, stepped |
| White / Quiet | `#F5F7F8` / `#A7B4C3` | what matters / the rest |
| Teal, TealDeep | `#2EC4B6`, `#134843` | things you can press or that are on: main button, chosen option, playing |
| Blue | `#2B7FD9` (text `#7CB5F2`) | one meaning: this pack is in WhatsApp |
| Red | `#FFB4AB` | errors and deleting |

`LookTest` checks the contrast (4.5:1 for text, 3:1 for outlines and the badge) on every surface.

### Type

Google Sans Flex (SIL OFL 1.1, licence in `res/raw/google_sans_flex_ofl.txt`, readable in About). Four static cuts of
Latin text, about 115 KB each; the headline cut has the font's round terminals. The font has no arrows, ticks or
bullets like `→ ↔ ✓ ●`: use an icon or a word, or the phone falls back to another font.

### Shapes

A sticker with a sound sits on a tile with one small corner, like a speech bubble; one without sound has four equal corners.
No border is drawn on people's stickers; only the tile that is playing gets a teal ring.

## Why

- **Create row at the bottom:** making a sticker is the app's job, and three unlabelled icons in the top corner hid it.
- **Paste link checks the text first** (same link parser as sharing) and reads the clipboard only on a tap: Android tells people about every read.
- **Shelves, then a pack page:** pack-wide actions (share, rename, delete) are rare, so they moved off the home screen and out of a "..." menu.
- **"Copy" instead of "filler":** the word says what it is; the sheet and the switch explain why WhatsApp needs it.
- **Picture never scrolls away:** crop, clip and quality are judged by looking at it.
- **The default Slider stays:** the replay graph is lined up with its 4 dp thumb (`TRACK_INSET` in `SectionPicker.kt`).
- **Animation only while playing**, one decoder at a time, API 28+; older phones, and phones with animations turned off, keep the still picture. First frames are cached (24 MB).
- **Always dark:** cut-outs with white outlines and the mark itself need a dark ground; so the system bars are set dark too.

Not done on purpose: a light theme, dynamic colour, gradients or glow, decorative birds, an animated launch screen, the icon's black
"body" as a surface colour behind user stickers.

## Looking at it without a phone

`ScreenshotsTest` starts the real `MainActivity` on Robolectric with drawn stickers, taps through the screens and saves
PNGs at 360 and 412 dp, at font scale 1.3 and in landscape. It is skipped unless `-Pmagpie.shots=DIR` is given; it needs the
core built for the PC (`cd core && cargo build --release`). It can't show video, sound, animated WebP or the system bars, and
it places dialogs itself.

## README screenshots and launch video
Both come from `ScreenshotsTest`, never from a phone: real screens, made-up stickers, nobody's reels.
- `docs/screens/*.png`: shots of `w360`, reduced to 256 colours.
- `promo()` (`-Pmagpie.shots=DIR -Pmagpie.promo=FRAMES`) draws the editor moving, 15 frames a second: crop and clip,
  then Remove background. FRAMES is a folder with a real clip's frames (names in the test's comment), so the video
  shows the app working on real footage and its screens can't drift from the app.
- The video's story is the app's point: you're scrolling, one second of a reel is perfect, you keep it as a sticker, and
  later a chat needs exactly that. A first version opened on a loud sticker in a chat with drawn characters: it sold the
  sound, not the point, and looked cheap.
- Clips and sound effects are from Mixkit, each checked as "Free License" (its "Restricted" clips are not allowed in
  ads); the music is made from sine waves. Sources are listed in `brag-output/v2/sources.txt`.
- The dog's cut-out in the video was made on a computer (two models, steadied over time), not by the app.
- The project (HyperFrames) is in the gitignored `brag-output/`.
