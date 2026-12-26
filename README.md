# Chess Reviewer (Android Overlay)

An Android overlay app (`overlay-reviewer/`) that uses on-device board vision (`MediaProjection`), an offline opening repertoire, and a bundled ARM64 Stockfish engine to highlight best moves and book lines directly over chess apps.

## Features

- **Board tracking** — `ScreenBoardTracker` and `BoardVisionEngine` detect the board grid, orientation, and piece placements across chess apps and layouts.
- **On-device Stockfish** — `ChessEngine` runs the bundled `libstockfish.so` (`arm64-v8a`) locally over UCI.
- **Offline opening repertoire** — `OpeningBook` loads `assets/openings.json`, with a long-press `OpeningSelectorOverlay` on the floating bubble to switch openings and variations.
- **Floating overlay UI** — `FloatingBubbleView` and `BoardHighlightView` managed by `OverlayService` (tap the bubble for a hint, long-press to pick an opening).

## Project Structure

- `overlay-reviewer/` — Android Studio / Gradle project (Kotlin, ViewBinding, `minSdk 26`, `targetSdk 35`, `arm64-v8a`).
- `.github/workflows/build-apk.yml` — GitHub Actions workflow that builds and publishes the debug APK on pushes to `main`.

## Build

```bash
cd overlay-reviewer
./gradlew assembleDebug
```

For signed release builds, provide `overlay-reviewer/keystore.properties` or set `KEYSTORE_FILE`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, and `KEY_PASSWORD`.
