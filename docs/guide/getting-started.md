# Getting started

## Dependencies

skinema publishes to Maven Central under `dev.hivens`. Add the Compose
integration module (it brings `-core` and `-skiko` transitively) plus
the native runtime for every platform you ship:

```kotlin
implementation("dev.hivens:skinema-compose:0.10.1")   // brings -core and -skiko
runtimeOnly("dev.hivens:skinema-natives:9.1-1:decode-linux-x64")
runtimeOnly("dev.hivens:skinema-natives:9.1-1:decode-linux-arm64")
runtimeOnly("dev.hivens:skinema-natives:9.1-1:decode-linux-musl-x64")
runtimeOnly("dev.hivens:skinema-natives:9.1-1:decode-linux-musl-arm64")
runtimeOnly("dev.hivens:skinema-natives:9.1-1:decode-windows-x64")
runtimeOnly("dev.hivens:skinema-natives:9.1-1:decode-windows-arm64")
runtimeOnly("dev.hivens:skinema-natives:9.1-1:decode-macos-arm64")
```

The two versions move independently, so take the pair the release notes name.
`skinema-natives` carries its own version, the FFmpeg build in the bundles
plus a repack revision, because the bundles change far less often than the
library does. It is not expected to match the library version, and the
soname the loader asks for is what ties a library release to a bundle:
0.10.1 is the n9.1 line, and an FFmpeg 8 bundle will not resolve against it.

0.10.1 compiles against Skiko 0.156.1, the copy Compose Multiplatform 1.13.0
ships. Skiko is `compileOnly`, so what runs is your Compose's own copy, which
makes 1.13 a floor rather than a preference, and it moved in 0.10.0. On
Compose 1.12 take 0.9.0, on anything older 0.7.0. On Android the same bump
asks for `compileSdk` 37.1 or later, which Compose 1.13.0's artifacts
require of whoever depends on them.

The natives classifier is `<tier>-<platform>`: pick one tier per platform.
`decode` (used here) is the complete LGPL build: the whole player, and every
encoder that adds no GPL surface; `core` trims to the modern decode essentials;
`full` adds the software H.264 and HEVC encoders and is GPL because they are.
See the README for what each tier carries and its license.

If you are not on Compose, depend on `skinema-core` alone (the player
and decoders) and optionally `skinema-skiko` (frames as
`org.jetbrains.skia.Image`). The module split:

| Module            | Contents                                                                                          | Runtime floor                    |
|-------------------|---------------------------------------------------------------------------------------------------|----------------------------------|
| `skinema-core`    | FFM bindings, demux/decode, pacing, `VideoPlayer`                                                 | JDK 22                           |
| `skinema-skiko`   | `VideoFrameImage`, `VideoPlanesImage`, `SubtitleOverlayImage`: frames and overlays as Skia images | Skiko (provided by your Compose) |
| `skinema-compose` | `VideoSurface`, `rememberPlayerState`, `VideoScale`                                               | Compose Desktop 1.12             |
| `skinema-natives` | trimmed FFmpeg in tiers, classifier jar per tier+platform                                         | --                               |

The library is compiled to JVM 22 bytecode, because `java.lang.foreign`
(the FFM API) went final in 22. You run on any JDK 22 or newer.

A Maven, sbt or Bazel build names `skinema-core-jvm` and
`skinema-compose-jvm` from 0.9.0 on: those tools read the root POM of a
multiplatform module, which carries no classes. Gradle resolves the plain
coordinates through the module metadata and needs nothing of that.

### On Android

The same `implementation("dev.hivens:skinema-compose:0.10.1")` resolves to the
Android build, with no natives to add and nothing else on this page applying:
the engine there is Media3 on the platform's decoders, and minSdk is 29. See
[android.md](android.md).

## Native runtime

The `skinema-natives` classifier jars each carry a trimmed FFmpeg build
(shared libraries) for one tier and platform: `core` is the lean modern
decode set (LGPL); `decode` adds the libass subtitle stack, every format
FFmpeg decodes natively, and the encoders that carry no GPL surface --
AV1, Opus, AAC, FLAC and the VAAPI pair (LGPL); `full` adds libx264 and
libx265 and is GPL for them alone. On first use the matching jar unpacks
into a per-user cache keyed by a content fingerprint, atomic and safe
across concurrent processes.

Without a natives jar on the classpath, skinema falls back to the
system's FFmpeg libraries (matched by exact soname). That is convenient
for development on Linux but is **not** what you ship: a user machine
has no guarantee of a matching FFmpeg. Always ship the classifier jars
for your target platforms.

Override the native search path when you need to point at a specific
build (a locally compiled bundle, a debugging copy):

- JVM flag: `-Dskinema.libav.dir=/path/to/bundle`
- environment: `SKINEMA_LIBAV_DIR=/path/to/bundle`

Precedence is property, then environment, then the unpacked bundle,
then the system loader.

On NixOS the bundle needs one step, because loading by absolute path places
only the library itself: the libraries IT needs still go through the normal
search, and the nix store is not on it. The `core` tier asks for nothing but
the C library and works untouched; the desktop tiers additionally want libva
(GPU decode) and fontconfig (subtitle text), so they need those store paths
reachable. The usual nixpkgs treatment for a prebuilt binary applies, because
the bundle now carries a RUNPATH to extend:

```nix
# In a derivation that unpacks the natives jar:
nativeBuildInputs = [ autoPatchelfHook ];
buildInputs = [ libva fontconfig zlib ];   # zlib only on pre-0.8 bundles
```

`autoPatchelfHook` rewrites each library's RUNPATH to the store paths it
needs, and everything loads. Without a derivation, the same effect comes from
putting those lib dirs on `LD_LIBRARY_PATH` (through `makeWrapper` on the
consuming app).

If you would rather use a system FFmpeg than the bundle, point
`SKINEMA_LIBAV_DIR` at a directory collecting the libraries (a `symlinkJoin`
of `ffmpeg` + `libass`). The soname is pinned, so the package must
match the pinned major: with the n9.1 pin that is `ffmpeg_9`
(`libavcodec.so.63`); `ffmpeg_8` ships `.so.62` and will not resolve.

## The native-access flag

skinema's FFM calls are restricted methods. On JDK 24 and newer the JVM
warns on every restricted call unless you grant access at launch. Add
one of:

```
--enable-native-access=ALL-UNNAMED
```

or grant your own named module. If you use Compose, Skiko needs the
same grant, and so does `skinema-skiko`, which writes a frame's planes
into memory Skia draws from. `ALL-UNNAMED` is the simple choice for an
application launcher.

## A GraalVM native image

`skinema-core`'s jar carries its own reachability metadata under
`META-INF/native-image/dev.hivens/skinema-core/`, so `native-image` needs no
configuration from you for the library itself: every foreign call shape, the
callbacks FFmpeg and libass make back into it, and the JDK entries the audio
sink needs are all declared there, along with the `SharedArenaSupport` option
the player needs. Pass
`--enable-native-access=ALL-UNNAMED` to `native-image` as well as to the
launcher.

Two things are yours to arrange:

- **The natives.** The bundle is deliberately not registered as an image
  resource, because a binary carrying its own FFmpeg duplicates tens of
  megabytes on a machine that has the libraries anyway. In an image the
  classpath probe finds nothing, so point `skinema.libav.dir` or
  `SKINEMA_LIBAV_DIR` at the av* set you ship beside the binary, or let it
  fall through to a system FFmpeg of the pinned major. To put the bundle
  inside the image instead, register `dev/hivens/skinema/natives/**` as a
  resource in your own metadata.
- **The audio sink**, if you use the built-in one. `native-image` writes
  `libjsound` next to the executable and the platform's audio code looks for
  it under `java.home`, which an image does not set, so run with
  `-Djava.home=<the directory holding libjsound>`. On macOS that library is
  not written at all and the sink cannot open however the image is run --
  there, hand `VideoPlayer` a `sink` of your own and play through your audio
  library.

Everything else is exercised in a real image on Linux, macOS and Windows
before each release: a file, a seekable stream, a forward-only stream, a
rendered subtitle frame and an audio line.

## Your first player

```kotlin
import dev.hivens.skinema.libav.MediaInput
import dev.hivens.skinema.player.VideoPlayer
import dev.hivens.skinema.compose.VideoSurface
import dev.hivens.skinema.compose.VideoScale
import java.nio.file.Path

val player = VideoPlayer(MediaInput.File(Path.of("background.webm")), loop = true)

// Compose Desktop:
VideoSurface(player, Modifier.fillMaxSize(), scale = VideoScale.Cover)
```

`VideoPlayer` opens the file on its own decode thread and never throws
from the constructor: an unplayable file surfaces as
`VideoPlayer.State.Failed`, not an exception. Watch `player.state` (see
[video-player.md](video-player.md)) and show your own fallback when it
fails. Close the player when you are done with it, since it holds a decode
thread and native memory:

```kotlin
player.close()
```

If you are not on Compose, poll frames from your own render loop instead
of using `VideoSurface`:

```kotlin
player.acquireFrame()?.let { frame ->
    // frame.rgba (RGBA8888, stride width*4), frame.width, frame.height, frame.ptsNanos
}
```

See [compose.md](compose.md) for the draw-it-yourself path in full, and
[formats-and-behavior.md](formats-and-behavior.md) for the contract the
player guarantees.

## Next steps

- Sound: [audio.md](audio.md), pass `audio = true`.
- Subtitles: [subtitles.md](subtitles.md), off by default and enabled
  per track.
- Seeking, rate, stepping, metadata: [video-player.md](video-player.md).
- A playlist: [video-player.md](video-player.md), where `setSource` puts the
  next file on the player you already have, so the queue and its order
  stay yours.
