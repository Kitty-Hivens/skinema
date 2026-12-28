# skinema roadmap and working memory

This file is the project's memory. Decisions land here together with their
reasoning so work can resume after any pause without re-deriving them. When
a decision changes, edit the entry and say why, rather than silently rewriting it.

## 1. Why this exists

The JVM desktop has no usable video story. JavaFX Media supports a handful
of formats and interoperates badly with Compose; vlcj drags a full libvlc
install; JavaCV is a heavyweight JNI wrapper stack; Compose Multiplatform
ships no desktop video component at all. skinema fills that gap with the
smallest honest stack: FFmpeg for decoding (the only realistic cross-format
engine), hand-written FFM bindings (no JNI, no generated monster), Skia
images out, a composable on top.

Primary consumer: the Nexira launcher, with animated and video backgrounds,
later transparent video overlays for its widget system. The consumer shapes
every scope call below: a background renderer may refuse a weird file; an
editor may not. We are the former.

## 2. Ground rules

- **Consumer-shaped, product-clean.** The API grows under consumer-shaped
  pressure from a harness inside this repo (the demo grown into a
  background testbed), never against imagination, but the primary
  consumer adopts only published artifacts once the hard problem is
  solved end-to-end, natives included. The product is not a test bench,
  and a half-solved library is worth less than none.
- **Fail closed per file.** Any file the pipeline cannot handle: log, skip,
  let the consumer fall back (static image). One code path, no heroics.
- **No network.** Local files only; the pinned FFmpeg builds are configured
  with `--disable-network`. A video library that physically cannot perform
  I/O beyond the file given to it is a feature, not a limitation.
- **Hand-written bindings.** jextract is an offline oracle for struct
  layouts and constants, never a code generator wired into the build.
- **Pinned natives.** Releases load the FFmpeg build we ship, never the
  system one. Development on Linux may use the system FFmpeg if it matches
  the pinned major.
- **Boring beats clever.** Software decode, one memcpy per frame, no GPU
  interop until a consumer actually needs it. (Since M27 a GPU does turn a
  frame's planes into colour as it draws them. No texture crosses for that, so
  the rule stands.)

## 3. Architecture

```
skinema-core      FFM bindings + demux/decode loop + pacing primitives
                  emits frames as RGBA, or in their planes for a reader that
                  asks (M27), with width, height and ptsNanos
                  zero UI dependencies, usable from any frontend
skinema-skiko     RGBA -> org.jetbrains.skia.Image (one memcpy), and planes ->
                  three images under a shader
skinema-compose   VideoSurface composable, redraws on the player's changes
```

Compose Desktop renders through Skiko (Skia); targeting skia `Image` as the
interchange type serves Compose for free while keeping core renderer-
agnostic. All FFmpeg access hides behind a `Libav` facade so the pure-Kotlin
upper layers (pacer, frame queue, rational math) compile and test without
natives.

Timing model: FFmpeg owns no clock. The decode thread produces frames with
their pts; the UI side asks "which frame should be visible now" against a
monotonic clock (Compose: `withFrameNanos`). Late frames are dropped, never
shown. The pacer is pure Kotlin and unit-tested.

(Corrected 2026-09-28. Since M6 the pacer thread publishes each frame at its
own pts, so the UI no longer decides timing, and polling on every UI frame
only redrew the window at the display's refresh rate for a file running at a
fraction of it. The UI now waits on the player's change count and draws when
something new was published. `withFrameNanos` is left with the job of
holding the surface while its window is not drawing. See M21. Since M22 it
also times how long the window takes to draw, which is how the surface
tells a hidden window.)

Audio (designed now, built later): pacing depends only on the `MediaClock`
interface. Silent playback runs on the wall-time `PlaybackClock`; when a
player gains sound, its audio sink becomes the clock, because a DAC consumes
samples at its own immutable rate, so audio masters and video follows,
never the reverse. Bolting sound onto a video API built around a wall
clock is how players end up with two competing clocks; the seam exists
precisely so nothing inverts later. Each player owns its sink and syncs
itself; simultaneous sources stay independent because the OS audio server
(PipeWire / WASAPI / CoreAudio) mixes client streams, and there is
deliberately no global media clock and no in-process mixer. Volume policy
and ducking across sources are the consumer's domain. swresample and the
audio decoders sit in the pin and the trimmed-build whitelist for exactly
this.

## 4. FFmpeg pin

Pinned line: **FFmpeg n9.1.x, LGPL, shared** (pinned 2026-12; n9.0.x from 2026-08, n8.1.x before that).
The n8.1 -> n9.0 move changed no struct offset the bindings read, only the
six sonames and `AV_CODEC_ID_VP9`, both re-captured with the oracle.

The n9.0 -> n9.1 move inside the major changed less still, and that is measured
rather than assumed: the oracle run against 9.1 headers matches on all six
sonames, on every struct offset, and on every ABI constant including
`AV_CODEC_ID_VP9`. Two struct SIZES grew eight bytes each, `AVFormatContext`
480 -> 488 and `AVCodecContext` 864 -> 872, which is a field appended at the
end. Both are transcribed; they are reinterpret lengths rather than
allocations, and nothing reads the bytes that grew, so a consumer whose system
library is still on 9.0 is unaffected.

| Library    | soname major (n9.1) |
|------------|---------------------|
| avutil     | 61                  |
| swresample | 7                   |
| swscale    | 10                  |
| avcodec    | 63                  |
| avformat   | 63                  |
| avfilter   | 12                  |

Rules:

- Load by exact soname (`libavformat.so.63`), never the bare name, because
  majors coexist on real systems and the unversioned symlink belongs to -dev
  packages. The table lives in `LibavLibrary` with a matching test.
- `avformat_version()` (and siblings) are checked right after load; a major
  mismatch is a clean refusal, not a compatibility dance.
- Struct offset tables are per-major. Bumping the pin = a PR where CI runs
  the integration suite against the new build on every OS.

Binary sources, by stage:

| Stage   | Linux                 | Windows               | macOS                |
|---------|-----------------------|-----------------------|----------------------|
| Spike   | system FFmpeg 8.1     | --                    | --                   |
| v0.1    | BtbN n8.1 lgpl-shared | BtbN n8.1 lgpl-shared | skipped              |
| Endgame | own trimmed CI build  | own trimmed CI build  | own trimmed CI build |

BtbN (github.com/BtbN/FFmpeg-Builds) does not build macOS; Homebrew dylibs
drag a dependency tree and are not redistributable as-is. macOS support
therefore arrives together with our own trimmed builds.

Trimmed build configure baseline: `--disable-everything --enable-shared
--disable-programs --disable-network`, then a whitelist (the script,
tools/build-natives.sh, is authoritative): demuxers mov/mp4,
matroska/webm, gif, apng, image2 and the still pipes, plus the
standalone-audio set (ogg, mp3, flac, wav, ac3, eac3); video decoders
h264, hevc, vp8, vp9, av1 (libdav1d for software decode, since the native
av1 decoder has no software path and runs only behind a hwaccel: corrected
2026-09-27, this said the native decoder was too slow, see M11), mjpeg,
png, webp; audio decoders aac, ac3/eac3, alac, opus, vorbis, mp3, flac and
WAV pcm (s16/s24/s32/float, the real-life set
added 2026-06-11: movie-rip tracks, m4a lossless, DAW exports);
libswscale + libswresample; libavfilter trimmed to exactly the
playback-rate chain (atempo + abuffer/abuffersink, added in M8);
subtitle demuxers (ass, srt, webvtt, sup) and decoders (ass/ssa,
srt/subrip, mov_text, webvtt, pgssub, dvdsub) since M9. The M9 bundles
also carry libass (shared, soname 9; static freetype + harfbuzz folded
in, symbols hidden) and fribidi (shared, because LGPL must not fold into the
libass binary, and the webp-pair preload pattern resolves it). Linux links
the system fontconfig (universal on desktops); Windows uses DirectWrite,
macOS CoreText. libunibreak is deliberately off, being optional, and a
system copy must not become a silent dependency. Expected size: 11-15 MB
per platform against ~70 MB for a full build.

Modular tiers (M16, 2026-06): the whitelist above is the union, not a
single fixed bundle. `tools/build-natives.sh` assembles it from a FEATURES
set, where each feature gates both its source-built dependency and its slice
of the demuxer/decoder/parser/encoder/muxer list, so one script produces
three curated tiers, because some support (the libass stack above all)
weighs a lot and not every consumer wants it. The always-on base is the
core playback set (H.264/HEVC, the native audio decoders, the still images,
the containers, the atempo chain); each tier layers features on:

| Tier     | Features over the base                                           | License |
|----------|------------------------------------------------------------------|---------|
| `core`   | av1 vpx webp                                                     | LGPL    |
| `decode` | + hwaccel + subs (libass) + formats + enc-vaapi enc-av1 enc-opus | LGPL    |
| `full`   | + enc-h264 enc-hevc (x264/x265)                                  | GPL     |

Three of the five encoder features carry no GPL surface, so they ride
`decode` as well as `full`. `enc-vaapi` (M13) is the hardware H.264/HEVC
encoder, whose codec lives in the GPU driver; it is Linux/VAAPI only and a
no-op elsewhere. `enc-av1` (SVT-AV1) and `enc-opus` (libopus) are BSD
software encoders and run everywhere. So the LGPL tier can WRITE AV1
video, Opus/AAC/FLAC audio, and H.264/HEVC through the GPU on Linux, and
what the GPL tier buys is specifically SOFTWARE H.264 and HEVC.

The `formats` feature is every native decoder, demuxer, parser and bitstream
filter the pinned FFmpeg builds, plus the two deinterlacers. Native means no
external library, so it adds no dependency and stays LGPL. It rides decode and
full and is left out of the lean core tier, which is the policy in #10
generalized: broad support is cheap once the lean consumer can opt out.

It is expressed by NOT disabling those classes rather than by naming their
members, and the inversion is what makes it maintainable. A list of names goes
stale at every pin bump, silently and in the direction that ships less, which
is how three image demuxers were missing for a release line. What makes the
inversion safe is `--disable-autodetect`, which the build already sets: a
component needing an external library is not built unless that library was
enabled, and the hardware wrappers are gated the same way, so what is left
after the classes we do not want are turned off is exactly the native set.

The measured reason to stop curating it: a full FFmpeg carries all 553 decoders
and all 378 demuxers in 21 MiB of libavcodec and 3.2 MiB of libavformat, where
the hand-written lists named 145 and 39. The write side stays deliberate, with
the encoders and muxers still named one by one, so the bundle is broad on the
way in and narrow on the way out.

A bundle stays LGPL until `enc-h264` or `enc-hevc` pulls in GPL x264/x265, so
`core` and `decode` are LGPL and only `full` is GPL. The LGPL path is a
first-class tier now, for writing as well as reading, not "ship your own
FFmpeg". enc-hevc (x265) ships on every platform since the source patch that
answered issue #22 (x265 4.1 sets pre-3.5 cmake policies to OLD, which cmake
4.x refuses; the build rewrites those lines rather than pinning an old cmake
into three CI images). CI builds the 3 x 8 tier-by-platform matrix; the
natives module publishes each as the classifier `<tier>-<platform>`.

## 5. Bindings

Surface: roughly 30 functions, namely avformat_open_input,
avformat_find_stream_info, av_find_best_stream, av_read_frame,
av_seek_frame, avformat_close_input; avcodec_find_decoder,
avcodec_alloc_context3, avcodec_parameters_to_context, avcodec_open2,
avcodec_send_packet, avcodec_receive_frame, the alloc/unref/free family for
AVPacket and AVFrame; sws_getContext/sws_scale/sws_freeContext; av_strerror,
av_dict helpers, av_log_set_level. Downcall handles only; no upcalls in
v0.1 (no custom AVIO, no log callback).

Struct access is minimized: everything reachable through a function goes
through the function (`avcodec_parameters_to_context` instead of reading
codecpar fields). Direct offsets are limited to the unavoidable set:
`AVFrame.data/linesize/pts`, `AVFormatContext.streams/nb_streams`,
`AVStream.time_base`. Offsets come from a one-off jextract pass over the
pinned major's headers and are committed as a per-major table.

Memory discipline: one confined Arena per decode session, owned by the
decode thread, used only for out-parameters, strings and dicts. Everything
FFmpeg allocates is released through the matching av_*_free function, never
through the Arena.

Known traps (each verified the hard way elsewhere; do not rediscover):

1. `AVERROR(x)` is negative errno and **errno values differ per OS** --
   EAGAIN is 11 on Linux and 35 on macOS. Error constants must be
   platform-dependent or the receive loop never terminates on macOS.
2. FFmpeg logs to stderr by default; call `av_log_set_level(QUIET)` at init
   instead of wiring an upcall. The upcall is unavailable rather than merely
   unwanted: `av_log_set_callback` passes a `va_list`, which the finalized
   `java.lang.foreign` cannot receive. Quiet costs the diagnosis, since a
   failed call answers with an errno while FFmpeg's log names the cause, so
   the level is a knob (`skinema.libav.log` / `SKINEMA_LIBAV_LOG`) that
   stays quiet unless a run asks. See issue 116.
3. FFM pointer dereferences need `.reinterpret(size)`, since a raw pointer read
   yields a zero-length segment and an IndexOutOfBoundsException on first
   access.
4. `MethodHandle.invoke`, not `invokeExact`, and that is measured rather
   than assumed. `invokeExact` needs every call site's static types to match
   its handle exactly, and a mismatch is a `WrongMethodTypeException` at
   runtime rather than a compile error, across two hundred bindings. What
   it buys here is nothing: 50M calls of a trivial native function came out
   at 9 to 13 ns per call either way, the difference inside the run-to-run
   noise and negative in two of three rounds. Nothing here calls libav per
   pixel; the hot paths run per packet and per frame, a few thousand calls a
   second, each wrapping orders of magnitude more native work than the call
   overhead.

## 6. Frame pipeline

```
decode thread:  av_read_frame -> send_packet -> receive_frame (YUV)
                -> sws_scale into a queue cell (RGBA, reused), or the planes
                   copied into it as they lie (M27)
pacer thread:   wait until the head cell's pts is due -> swap its array
                into the mailbox's writing slot -> publish
UI side:        latest-frame mailbox; acquire the freshest; drop late
```

- Decoded video is YUV; swscale converts to RGBA at one chokepoint. The
  whole format zoo collapses there. The one format that need not go through
  it is eight-bit 4:2:0, which is most of what there is, for a reader that
  draws from planes (M27).
- 1080p RGBA is ~8 MB/frame, ~250 MB/s at 30 fps, trivial memcpy
  bandwidth, but **buffers must be reused** (double/triple buffering);
  allocating per frame churns the GC.
- On the Skiko side every `Image` must be closed BY THE LIBRARY, since Skia
  objects hold native memory and waiting for the finalizer is a leak in
  practice, and the only question is when. Not when it is replaced: the
  drawing thread may still be painting with it, and freeing it there is a
  native crash rather than a wrong picture. When nothing can name it any
  more, which is one live borrow per side (M19).
- Variable frame rate is normal, not an edge case: pacing is by pts, never
  by an assumed 1/fps step.

## 7. v0.1 scope

In: local files; play, loop, seek-to-frame; RGBA software pipeline; alpha preserved where the codec carries it (VP9/webm);
GIF / APNG / animated WebP through the same pipeline (covers the consumer's
"animated background" category for free).

Out (explicitly, revisit only with a consumer in hand): ~~hardware decode
and GPU YUV shaders~~ (hardware decode landed in M11; zero-copy GPU->Skia
interop still deferred); network sources and custom AVIO; Dolby Vision
profile 5 (a proprietary colorspace, out of scope forever unless
licensing changes).

Audio is not in v0.1 but is no longer indefinite: the clock seam is in
place (section 3) and audio lands as milestone M5 with its own consumer,
at an unhurried pace.

Animated WebP is the one format FFmpeg cannot decode (never merged
upstream; even a full build refuses files its own encoder produced), so
skinema covers it with a second tiny FFM binding: libwebp's
WebPAnimDecoder (`dev.hivens.skinema.webp`, ~7 downcalls, its own oracle
at tools/webp-oracle.c). FrameSources routes RIFF/WEBP there when
libwebpdemux is loadable, where frames arrive as RGBA with millisecond
timestamps and no swscale, and falls back to libav otherwise (stills
decode, animations fail closed). The capability is optional by design:
the trimmed bundles will carry libwebp + libwebpdemux; until then,
system copies serve. The animated-background category is therefore
GIF + APNG + animated WebP, all tested, alpha included.

## 8. Edge-case policy ("the circus")

The compatibility surface is a bounded list, not an open-ended swamp --
FFmpeg already absorbs 25 years of malformed files. What leaks through to
us: VFR timing, rotation side-data (phone videos), 10-bit/HDR pixel
formats, alpha, files FFmpeg itself rejects. Policy: correctness for the
common 95 percent, graceful skip for the rest, and compatibility bugs are
triaged at the maintainer's discretion, which is stated plainly in the
README once the library is usable.

## 9. Testing

- Pure units: pacer, pts/rational math, frame mailbox, soname table --
  no natives involved.
- Semantic integration tests: tiny fixture videos generated by the ffmpeg
  CLI at test time (not committed binaries), decoded through the real
  bindings, asserted on meaning (frame counts, exact pts grids, solid-
  color pixels within tolerance, alpha survival) rather than on pixel
  checksums: swscale is not bit-exact across versions and SIMD paths, so
  hard checksums would pin an implementation detail. Tests skip (not
  fail) where the CLI or the pinned libraries are absent. Decode is
  deterministic computation, and unlike GUI/OS-integration native code it
  is genuinely CI-testable, including on macOS runners (both archs)
  standing in for hardware we do not own.
- The bindings layer stays small enough to read in one sitting; that is a
  maintainability requirement, not a style preference.

## 10. Distribution and licensing

- skinema: Apache-2.0.
- FFmpeg: licensed per tier (the modular FEATURES, section 4). `core` carries
  no encoders. `decode` carries every encoder that adds no GPL surface: the
  VAAPI hardware H.264/HEVC pair (M13), whose codec runs in the GPU driver, and
  since M18 the BSD SVT-AV1 and libopus plus FFmpeg's own AAC and FLAC, so it
  is the complete LGPL WRITER as well as the complete LGPL player. What `full`
  adds is specifically the x264/x265 SOFTWARE encoders, which are GPL, so
  `--enable-gpl` flips only that tier's build (M10 records the encode pivot,
  M12 the software subsystem, M13 the LGPL GPU path, M16 the GPL tier, M18 the
  line moving to where it belongs). **Dynamically linked shared libraries
  only**, license texts shipped (the GPL text on `full`, LGPL on the rest), and
  the source of the exact build referenced, which is our own CI artifact, since every
  dependency is built here from a pinned tarball with a recorded sha256 and no
  third party's binary enters a bundle (section 13). Static linking is off the
  table. A consumer needing LGPL takes `core` or `decode`; only one shipping
  `full` takes on GPL.
- Natives packaging: per-tier/OS/arch classifier jars `<tier>-<platform>`
  (the lwjgl/skiko pattern) carrying the trimmed runtime plus an `index.txt`;
  NativeBundle deploys them to a fingerprint-keyed per-user cache (atomic,
  race-safe), keyed by platform so the loader stays tier-agnostic.
- Natives versioning: `skinema-natives` is versioned as the FFmpeg build it
  carries plus a repack revision (`<ffmpeg>-<revision>`), NOT as the library
  (M17). A library release republishes none of the ~211 MiB of bundles; they
  move only when their bytes do. Consumers pair the natives version the
  release notes name with any library version that names it.
- Natives delivery is asynchronous by design: every platform build
  uploads independently to the rolling `natives-<ffmpeg version>` release
  the moment it passes its on-runner acceptance suite. A queued or broken
  platform delays only itself, never a release and never the other
  platforms, and a rebuild replaces just its own asset. Matches the
  platform tier model: a missing community-tier build degrades that
  platform, nothing else. macos-x64 was cross-compiled on the arm runner
  and shipped without an on-metal acceptance run, an arm JVM being unable to
  load x86_64 dylibs, which was exactly what community tier meant. It is no
  longer built (2026-12): Apple ships no Intel machines and the hosted Intel
  runners went with them, so an Intel mac takes the system-FFmpeg route.
  linux-arm64 (added in
  M8) is NOT in that boat: GitHub's free arm64 runners are real
  machines, so it builds and passes the acceptance suite on metal like
  the first-class platforms.

## 11. Milestones

- **M0 (spike): DONE (2026-06-10).** Linux, system FFmpeg 8.1.1, through
  the real hand-written bindings (`Libav`/`VideoDecoder`, offsets from
  `tools/layout-oracle.c`). Results: H.264/mp4 (1/15360 base) and VP9/webm
  (1/1000 base) both decode with pts landing exactly on the frame grid
  (verified against testsrc2's burned-in timecode); 1080p30 H.264
  decode+swscale-to-RGBA costs ~10.6 ms/frame on the dev machine, ~94 fps
  capacity, so 30 fps playback uses about a third of one core, comfortably
  inside the background budget. Verdict: Panama-FFmpeg is routine, not
  pain. Bindings call through adapting `MethodHandle.invoke`; tightening
  hot paths to `invokeExact` is an M1 option, not a need at this cost
  profile. Run it: `./gradlew :skinema-demo:spike -Pinput=<video>
  -Pout=<dir> [-Pframes=N]`.
- **M1 (core): DONE (2026-06-10).** PlaybackClock (pausable/seekable media
  clock, fake-clock tested), TripleBuffer (tear-free latest-frame exchange,
  zero copies), VideoPlayer (dedicated decode thread, producer-paced by
  pts, loop-on-EOF, frame-precise seek via keyframe + decode-forward,
  fail-closed Failed state covering open and mid-decode errors), decoder
  seek/flush bindings, `skinema.libav.dir`/`SKINEMA_LIBAV_DIR` bundled-
  natives override, Linux CI against the pinned BtbN n8.1 runtime.
  Resolved on the way: core ships with NO coroutine dependency, and the
  consumer polls `acquireFrame()` on its own cadence and reads `state`;
  adapters belong to skinema-compose. Found on the way: the native
  vp8/vp9 decoders silently drop the webm alpha side-channel. Software
  decode therefore swaps to libvpx for every 8-bit vp8/vp9 stream (see
  `pickDecoder`), so trimmed builds must carry libvpx. (Corrected
  2026-09-27: this said "for those streams", and the swap was never limited
  to alpha ones, which is also why AUTO never reached the GPU for VP8/VP9.
  See M11.)
- **M2 (skiko + compose): DONE (2026-06-10), and the consumer wired it in
  2026-08.** VideoFrameImage raster-copies a frame into a Skia image and
  closes the previous one (straight/UNPREMUL alpha); deliberately
  core-independent, since it takes width/height/bytes, so skinema-compose is
  what ties core and skiko together. VideoSurface pumps frames on
  `withFrameNanos` (a hidden window stops polling for free), scales via
  pure `destinationRect` (Cover/Fit, unit-tested), and draws nothing
  before the first frame or after a failure, so fallback visuals stay the
  consumer's job. skinema-demo plays a file in a bare Compose window:
  `./gradlew :skinema-demo:run -Pvideo=<file>`, verified live against
  the 1080p fixture. Pins follow the consumer: Compose 1.11.0, Skiko
  0.144.6, and skiko stays compileOnly (the consumer's Compose provides
  it at runtime). M2 closes here: the early Nexira wiring originally
  planned for this milestone is deliberately dropped, because co-developing the
  product against a moving API doubles every change, so the launcher
  adopts a published artifact after M4 instead (see the adoption bar
  below).
- **M3 (natives pipeline): DONE (2026-06-10).** Landed:
  the trimmed build recipe (`tools/build-natives.sh`) proven locally --
  8.7 MB for all five libraries against ~70 MB full, suite green against
  it in strict mode; fixtures moved from mpeg4 to libx264 because tests
  must exercise exactly the shipped whitelist (mpeg4 is not in it, and
  h264 was never suite-covered before); SKINEMA_REQUIRE_CAPS makes CI
  fail loudly instead of skip-faking green; the test matrix runs
  Linux/Windows (pinned BtbN via the dir override, the same mechanism
  the bundles use) and macOS (brew, until our mac builds land), all
  three green; packaging decided and implemented as per-platform
  classifier jars with an index.txt, deployed by NativeBundle into a
  fingerprint-keyed per-user cache (atomic rename, crash/race-safe,
  upgrades never overwrite mapped libraries), load precedence
  prop > env > bundle > system; the headless soak runner measures the
  adoption bar (2-minute smoke: exact 30 fps pacing, RSS flat after
  warm-up). The natives workflow is green on all seven platforms, each
  delivering independently to the rolling release after its on-runner
  acceptance suite. The script emits a flat, jar-ready
  bundle/ (soname-named real files + licenses + fingerprint index);
  skinema-natives packs bundles into classifier jars from the release or
  a local build. The whole shipping path is proven end to end on Linux:
  jarLocal -> classpath -> NativeBundle fingerprint cache -> a full-rate
  1080p30 soak with zero overrides set. The windowed harness
  (`:skinema-demo:harness`) runs several players at once, surfaces
  unmount/remount while players keep running, and renders a failed
  source as the consumer's fallback cell, which immediately earned its
  keep: core's volatile `state` is invisible to composition, so
  skinema-compose grew `rememberPlayerState` (frame-clock poll, one
  volatile read per frame). CI dogfoods the shipped bundles: the test
  matrix downloads OUR release assets on all three platforms instead of
  BtbN/brew. Soak verdicts: one hour of looped 1080p30 through the
  bundle path = 103k frames with RSS FALLING from 161 to 99 MB (the JVM
  returned memory mid-run) while a 24-player stress saturated the same
  machine; 96 surface mount/unmount cycles hold a flat post-GC heap
  baseline (263-269 MB) with RSS an asymptote, and the harness's churn
  mode exists for exactly this question. 24 simultaneous 1080p30 players
  pace at ~5.8 cores and ~94 MB RSS each.
- **M4 (publish): DONE (2026-06-10, tag v0.1.0).** The libtray recipe
  verbatim: vanniktech maven.publish 0.36.0 to the Central Portal,
  gpg-cmd signing, shared POM config in the root for every module that
  applies the plugin. skinema-core/-skiko/-compose publish as libraries;
  skinema-natives publishes an (empty) main jar with the four platform
  bundles attached as classifiers, assembled straight from the rolling
  natives release, libwebp included on every platform. README is the
  public face: usage, format table, the behavior contract, the compat
  policy, licensing. Release flow: tag vX.Y.Z, then
  `publishToMavenCentral -PappVersion=X.Y.Z --no-configuration-cache`.
  The adoption bar now lacks only its last clause: an API that holds
  still for a full milestone, counting from 0.1.0.
- **M5 (audio): core DONE (2026-06-10).** AudioDecoder (decode +
  swresample to S16LE stereo at the source rate; flac decodes
  sample-exact, aac with its priming/padding), PcmSink (JavaSound in
  production, a deterministic fake for CI, since runners have no audio
  device), AudioClock (media time = samples the DAC consumed; pause and
  underrun freeze it by construction; detachToWallTime is the failure
  hatch so a dead audio thread cannot freeze video), AudioPipeline (own
  thread + confined arena, blocking sink writes ARE the pacing,
  sample-precise seek cropping, drain-then-wrap looping). VideoPlayer
  grows `audio` and `setVolume`; with sound on, the audio clock masters
  pacing and video never re-anchors it, so loop wraps wait for the audio
  side to restart time. Audio-only files play frameless through the
  normal lifecycle. The sync proof is a test: a manually-advanced fake
  DAC releases exactly the frames up to its position. The video-facing
  API gained only additive parameters with defaults, so the adoption
  bar's stability clause holds.

  Player-control polish followed the core (commits 3895e42..ab9cf55):
  the seek/landing handshake (audio freezes its sink at the anchor until
  the video side reports its decode-forward landing, so video lands
  against standing time instead of chasing a running clock); seek
  coalescing (a burst supersedes the landing in progress, so one landing
  at the final target, not one per press); `seekBy` accumulating against
  an always-valid intended playhead, NOT the live clock (the clock stands
  at the old anchor mid-landing, so reading it made backward bursts land
  at the wrong place, sometimes walking upward, measured and fixed via
  the `:skinema-demo:seekbench` tool); resume re-anchoring audio to the
  on-screen frame; the `State.Seeking` advertisement for a loading
  affordance; and the landing drop-run decoding without converting
  (`FrameSource.convertLast`).

  The intermittent post-seek freeze ("то работает, то нет",
  load-dependent, present at both the 100 ms and 200 ms line buffers) is
  ROOT-CAUSED as of 2026-06-11, and a full-library audit found it in plain
  logic, not device jitter. With an audio-mastered clock, video parks in
  awaitClockWrap after its EOF until the audio wraps time; commands
  arriving during the park were handled with decoder = null, so a seek
  re-anchored the audio but never repositioned the video. A target past
  half the duration froze the picture until the audio reached its own
  end of stream; a nearer target self-healed behind a catch-up chase.
  The window opens on every loop wrap (the audio tail plus its drain
  latency, which stretches under load, hence the load dependence), so
  live seeking hit it intermittently. Fixed: park commands run against
  the real decoder and a landed seek ends the park, with a deterministic
  regression test built on a bounded blocking sink.

  The same audit hardened the rest of the seek path: relative seeks now
  resolve on the decode thread (a seekBy/stamp TOCTOU could eat one
  press of a burst); the seek prefill is deferred until the sink runs
  again (a cropped remainder larger than the line buffer block-wrote a
  stopped line, a self-deadlock, since the start() that frees it lives
  on the same thread, and FLAC allows 65535-sample blocks); the EOF
  drain became a clock-based wait that stays on the command queue
  (sink.drain() deafened the audio thread for the whole buffered tail,
  exactly inside the wrap window, and drain() left PcmSink with it); and
  AudioClock clamps media time monotonic between re-anchors (some
  backends reconcile framePosition non-monotonically around a
  flush/restart). SKINEMA_DEBUG_SEEK additionally prints the sink
  position at flush/anchor/start for anchor forensics.

  A SECOND root surfaced minutes into the live listen (2026-06-11,
  reproduced headless by seekbench with the new diagnostics): when the
  video landing finishes BEFORE the audio thread processes its half of
  the seek (it reads commands only between blocking writes), the pace
  loop computes the next frame's wait against the still-running
  pre-seek clock and sleeps the whole seek distance, so a +10s press
  froze the picture for exactly ten seconds over normally playing
  sound, and nothing wakes that sleep when the audio anchors the clock
  moments later. Codec asymmetry explained the "mp4 freezes, webm does
  not" observation: sparse-keyframe h264 lands in tens of milliseconds
  and loses the race; av1/vp9 landings are slower and win it. Fixed:
  pace sleeps cap at 50 ms (PACE_RECHECK_NANOS), so a mid-sleep
  re-anchor is noticed within one period. The anchor-jump theory took
  its first data hit the same session: posAtFlush == posAtAnchor ==
  posAtStart on every observed seek.

  The live listen on real hardware (2026-06-11, the same mp4 that froze)
  confirms both fixes: the intermittent freeze is gone. The wall-time
  spin-up extrapolation is REJECTED (decided 2026-06-11): during the
  line refill no sound is audible, so the standing clock is honest --
  extrapolating would run the picture ahead of sound that has not
  started yet and leave a persistent ~fill-length A/V offset after
  every seek unless slew-back compensation is added on top. The
  deterministic ~one-buffer post-seek hold therefore stays, documented
  as the cost of the underrun-proof 200 ms buffer; if it ever matters,
  the lever is a smaller buffer on a lower-latency backend, not clock
  fiction. Nothing blocks 0.2.0 anymore.

- **M6: DONE (released as 0.3.0, 2026-06-12).** The real-life audio
  codec set (ac3/eac3, alac, 24/32-bit
  and float WAV pcm) is in: whitelisted, natives rebuilt on all four
  platforms onto the rolling release (each through its on-runner
  acceptance gate), decoder tests dogfooding the shipped bundles green
  across the test matrix. Files from the wild (movie-rip audio tracks,
  m4a lossless, DAW exports) decode instead of failing closed;
  consumers get the new bundles with the next natives publish (0.3.0).

  The read-ahead frame queue (section 13's player-scenario knob) landed
  the same day: `readAheadFrames` (default 1, coerced 1..8) holds N
  converted frames of inventory between decode and presentation, so a
  decode stall (slow frame, disk, GC) stops costing the screen while
  inventory lasts. The architecture is a third actor: presentation
  moved off the decode thread to a per-player pacer thread that waits
  out each queued frame's pts and publishes by swapping arrays with
  the mailbox's writing slot, with no pixel copy anywhere on the path. A
  single-threaded queue (fill and release interleaved on the decode
  thread) was designed first and REJECTED on review: a stalled decode
  blocks the publisher itself, so inventory cannot present during the
  stall, which is the entire point. The pacer touches only heap
  arrays, the clock and the mailbox; the FFM arena stays confined to
  the decode thread. Rules that came with inventory: seeks flush the
  queue and land through it as forced frames (published past the
  pacer's state gate and late policy); EOF actions (loop wrap, the
  clock-wrap park, Ended) first wait for the pacer to drain the
  tail; a backward clock jump without a seek is a loop wrap, and a
  stranded pre-wrap tail (video outlasting audio) presents at the wrap
  instead of a lap later. One deliberate behavior change at any depth:
  pause no longer drops the in-flight frame, which presents after
  resume from inventory, which is strictly better. Depth 1 is
  otherwise today's semantics and stays the default; backgrounds keep
  it, a player scenario passes 3-5 (each step of depth is a full RGBA
  frame of memory, 8.3 MB at 1080p).

  A live-feel pass followed (2026-06-12), driven by the user skipping
  through a 60 fps 1080p AV1 webm. Found and fixed, in order: the
  pacer's pace waits were uninterruptible parks, so a landing paid up
  to the 50 ms re-check (queue mutations now wake them, through a mutation
  tick plus monitor waits); the fill side discovered a freed cell only
  via its 20 ms command-poll timeout, capping production below 60 fps
  and degrading high-rate content to the guard-frame slideshow (the
  pacer now drops a RoomFreed token into the command queue, taking 1113 ->
  3547 frames/min on that webm); video decode opened single-threaded,
  the codec-context default, putting a 5.5 s AV1 keyframe gap at ~1.5 s
  of seek landing (threads=auto cuts it ~3x; one new av_opt_set
  downcall). What remained is structural, since an exact seek must decode
  forward from the keyframe, so seeks grew the standard player
  answers: exact landings publish their keyframe immediately as a
  preview while the run works, and seek/seekBy gained an additive
  `exact = false` that lands on the keyframe outright, sound and the
  relative-seek base re-anchored to the landed pts (audio left at the
  request would run a keyframe interval ahead of the picture). The
  demo's skip buttons are inexact; scrubbing stays exact.

- **M7 (player surface, released as 0.4.0, 2026-06-12):** durationNanos on
  VideoPlayer, which is the container-reported value, the stream's own as the
  fallback, null for animated webp (WebPAnimInfo declares none, and a
  full decode up front is the only way to learn it; after one full lap
  the final frame's end time IS the duration, a cheap future upgrade
  if a consumer ever scrubs a looping webp). Frameless playback takes
  the audio side's value. The demo grew a timeline: dragging scrubs
  with inexact keyframe landings, release settles with an exact seek --
  both seek modes in their intended roles. The nonzero start_time edge
  (TS captures, IPTV) was recorded here as documented-not-handled, and is
  handled: both decoders normalize the timeline to a zero origin against
  the CONTAINER's start_time, the minimum across streams, so video and
  audio cannot drift apart, and every seek re-applies the offset before
  asking libav (`formatStartTimeNanos`, VideoDecoder). The entry said no
  supported format does this in practice; DVB ended that, since a
  broadcast recording is exactly a TS capture.

  Audio track selection followed (same date): AudioTrack enumeration
  (language/title via av_dict_get, channels, rate, the default
  disposition), an audioTrack constructor parameter, and LIVE switching
  -- selectAudioTrack swaps the decoder on the audio thread. Two
  ordering rules carry the protocol, both found by adversarial review
  before a line was written: freeze the sink BEFORE reading the
  playhead (the line plays its buffered tail through any slower
  ordering and the rebase would step the mastered clock backward --
  the one move the pacer's invariants forbid), and open the new
  decoder BEFORE closing the old (every failure, an unopenable track or a
  track shorter than the playhead, then means "nothing changed": the
  old sound resumes, no fallback branches). A successful switch
  reopens the sink at the new rate and re-anchors through
  AudioClock.rebase, the one synchronized point where a rate change
  cannot rescale history. A switch mid-landing re-freezes the fresh
  line for videoLanded.

  The metadata trio closed the milestone: chapters (start/end/title),
  format-level tags, and cover art as the stored png/jpeg bytes (the
  consumer's image stack decodes; mkv attachment-style covers are a
  different mechanism and out of scope). Found and fixed on the way: a
  file whose only video stream is the attached picture used to PLAY
  the cover as one-frame video and advertise Ended while the sound ran
  on. Such files now refuse the video open and go frameless. Known
  risk, recorded not handled: a JavaSound blocking write on a dead
  device raises nothing, and the failure hatch (detachToWallTime)
  fires only on exceptions, so a vanished device can freeze the
  pipeline silently. On PipeWire the server masks unplugs by rerouting;
  bare ALSA and Windows are where it would bite. A wall-deadline
  watchdog around the write (the tail-wait pattern) is the fix when
  the platform pass comes.

- **M8 (color correctness and playback control, released as 0.5.0, 2026-06-13):** the
  RGBA chokepoint honors what frames declare: the YUV matrix
  (BT.709/601/2020 and friends, via sws_setColorspaceDetails) and the
  sample range. swscale's silent default is BT.601/limited for
  everything, so every BT.709 (HD) file had been decoding through the
  wrong matrix, a small but measurable shift, strongest in saturated
  greens, and full-range streams played with crushed levels. Streams
  that declare nothing take the convention players agree on: HD
  geometry means BT.709, smaller means BT.601. Sources with no YUV
  matrix at all (paletted gif, rgba apng) refuse the details call and
  keep swscale's defaults, which is correct there.

  Playback rate followed: `setRate`, 0.5x-4x, pitch preserved. The
  engine is atempo behind hand-written avfilter bindings (the pin's
  sixth library; the trim carries exactly the atempo chain), wrapped
  as TempoFilter on the audio thread's one write path, where at 1.0 the
  stretcher does not exist and PCM flows untouched. The clocks gained
  the factor (AudioClock: media advance = device frames x tempo/rate;
  PlaybackClock scales wall deltas) with the same re-anchor rule as
  every other mutation: the new scale applies only forward. A live
  change is handled as a mini-seek (freeze the sink, read the
  playhead, rebuild the stretcher, re-scale the clock, re-crop the
  stream), because the line's buffered tail was stretched at the OLD
  tempo, and re-anchoring over it would leave a permanent A/V offset
  of the tail length times the tempo delta. Rejected on the same
  grounds: avfilter_graph_send_command for a smooth in-graph tempo
  ramp (it preserves exactly the state the re-crop makes stale) and a
  JVM-side WSOLA (more code to own for worse quality than atempo).

  Frame stepping closed the milestone: stepForward/stepBackward, both
  leaving the player paused on the stepped frame with time (sound
  included) re-anchored there. Forward is cheap, since the queue's head
  promotes to forced (a new FrameQueue.forceHead), or one frame
  decodes when inventory is empty. Backward is honest about VFR: the
  previous frame's pts is only knowable by decoding from the keyframe
  toward the shown one, so it runs that pass first and then lands an
  ordinary exact seek on the answer, at a keyframe run's cost,
  advertised through State.Seeking like any landing. The discovery
  pass keeps the pts run it decoded: which pts precedes which is a
  static property of the file, so the memo never invalidates and a
  repeated backstep pays one run, not two. Step landings skip the
  keyframe preview, because for a one-frame step it is a backward picture
  jump, not feedback. Repeated backsteps on sparse-keyframe content
  still cost a decode run each; the only lever past that is a frame
  cache (tens of MB at 1080p), not taken.

  linux-arm64 joined the platform matrix: a fifth bundle on the
  rolling natives release, built and acceptance-tested on GitHub's
  free arm64 runners (real metal, full suite, no cross-build
  caveat), a fifth classifier jar on the publication, a fifth row in
  the test matrix. The loader side needed nothing: nativesPlatform()
  has mapped aarch64 since M3.

  Rotation closed the section-8 leak-through: phone footage's display
  matrix surfaces as rotationDegrees (clockwise-to-apply, snapped to
  the quarter grid, since av_display_rotation_get reports the matrix's
  counterclockwise angle, display applies the inverse), and
  VideoSurface rotates at draw time: Cover/Fit math runs on the
  displayed (swapped) dimensions, the canvas turns about the rect's
  center, and the pixels are never touched: a transform, not a
  transpose.

- **M9 (subtitles, released as 0.5.0, 2026-06-13):** the full tier in one epic,
  libass-rendered text (ASS/SSA native, SRT/mov_text/WebVTT converted),
  bitmap tracks (PGS, dvdsub), external files, track enumeration and
  live selection; off by default, the pipeline starts lazily on first
  select. SubtitlePipeline is the audio pipeline's shape over the third
  stream type: own thread, confined arena, own format context, command
  queue, pendingSeeks handshake contract. The two adversarially-found
  rules that carry seeks: the demux refill gates on ANY stream's pts
  (subtitle packets are sparse; a subtitle-pts gate reads unbounded
  interleaved data deaf to commands), and the libass track flush policy
  is per-codec: native ASS packets embed stable ReadOrders that libass
  dedups across replays, converted codecs re-number from a decoder
  counter that resets on flush, so their track flushes on EVERY
  reposition and the 10s preroll (matroska cues align to video
  keyframes) replays the visible state. The converted-codec trap's real
  shape pins it in tests: a forward seek past the fed window re-numbers
  the landing cue into a ReadOrder collision and dedup eats the NEW
  event. The ASS style header comes from the opened decoder context's
  subtitle_header (converted decoders synthesize it there; codecpar
  extradata stays empty), the one direct AVCodecContext read in the
  bindings. Track switching always spawns a fresh pipeline: subtitles
  own no device, replacement IS the switch. Bitmap display sets convert
  to premultiplied patches once at decode time and live in a window
  schedule (a window closes at its own end, the packet duration, or the
  next event, where num_rects == 0 is the pgs clear); the PGS fixture is a
  synthesized .sup stream-copied into mkv, since no PGS encoder exists
  anywhere and dvdsub's encoder cannot take text input either. The Ass
  binding is optional like the webp pair (Ass.available; text refuses,
  bitmap plays on) and carries skinema's first FFM upcall: libass logs
  to stderr unless a callback is set and NULL is a no-op, so a
  MethodHandles.empty stub silences it, never dereferencing its
  arguments, va_list as an opaque pointer. mkv font attachments feed
  ass_add_font before the renderer initializes; VideoSurface composites
  the overlay inside the video's own rotation transform, mapped onto the
  pre-rotation rect and posting that storage-oriented rect back, so
  positioned ASS and bitmap planes stay glued to rotated footage rather
  than compositing upright over it. The CI flip then exposed a defect the
  skip-permissive green
  had hidden: linux libass loaded but exported zero symbols (the build
  script's `-Wl,--exclude-libs,ALL` localized libass's own ass_*
  alongside the static freetype/harfbuzz it meant to keep private), so
  the subtitle suites had been silently skipping all along; scoping
  exclude-libs to the two static archives fixed it. That false-green
  generalized the gate: SKINEMA_REQUIRE_CAPS lists the capabilities a
  bundle must load (decode,subs,webp), enforced in BOTH build.yml and
  natives.yml, so a broken bundle fails before it uploads, in the
  workflow that built it, plus a CapabilitiesTest asserting each
  listed capability loads independently of any fixture, the antidote to
  a skip reading as green. That gate then caught Windows shipping no
  libass at all: MinGW libtool refuses to fold a static archive into a
  DLL, so the static freetype/harfbuzz fold that works on Linux/macOS
  left the Windows libass DLL unbuildable. On Windows freetype and
  harfbuzz now ship as their own DLLs (the loader preloads them), and
  the four MinGW runtime libraries the bundle links (zlib, bzip2,
  libiconv, winpthread, a pre-M3 gap the runner's PATH had masked for
  the av* DLLs too) ride in the bundle and are preloaded by name. The
  Windows CI test strips mingw/msys from PATH so a green run proves the
  bundle is self-contained, not leaning on the toolchain.

- **M10 (direction change): encode + hardware, decided 2026-06-22.** The
  charter widens past decode-only software playback: the consumer now needs
  encoding/transcoding and GPU acceleration. Two consequences are recorded
  before any code so later work does not re-litigate them. Licensing:
  software H.264/HEVC encode means x264/x265, which are GPL, so the shipped
  FFmpeg flips to `--enable-gpl` and the natives become GPL, which is
  accepted. The
  README's LGPL paragraph and section 10 are rewritten only when GPL natives
  actually ship (an encode milestone), never before, so the public face
  never claims a licence the bundles do not yet carry. GPU encoders
  (NVENC/VAAPI/QSV/VideoToolbox) live in the driver and stay LGPL, so they
  are the licence-clean route to H.264/HEVC OUTPUT regardless.
  `--disable-network` survives both (writing a local file needs no I/O
  beyond it). Sequence: M11 GPU decode, M12 software encode + mux, M13 GPU
  encode, M14 transcode/record; CPU decode is the existing engine.

- **M11 (hardware decode): DONE, 2026-06-22. Negotiation corrected 2026-08-18, decoder choice corrected 2026-09-27, contexts corrected 2026-12-25, D3D11VA in the natives 2026-12-28.**
  VideoDecoder grew an opt-in GPU path behind `HwAccel` (OFF default / AUTO /
  REQUIRE), threaded through FrameSources and a VideoPlayer `hardware`
  parameter; `VideoPlayer.hardwareActive` (and `FrameSource.hardwareActive`)
  report whether it engaged, the only signal for a feature a GPU-less CI
  cannot test. AUTO tries VAAPI then NVDEC (Linux), DXVA2 then D3D11VA
  (Windows), VideoToolbox (macOS): a decoder hw config is matched with
  avcodec_get_hw_config, the device created with av_hwdevice_ctx_create, and
  skinema's FIRST upcall-carrying-logic installed at AVCodecContext.get_format
  pins the hw surface format (falling through to the software format is the
  graceful no-device answer). Decoded GPU frames download via
  av_hwframe_transfer_data into a reused sw frame, props copied so HDR/matrix
  detection still reads true, then run the existing swscale chokepoint, so
  the RGBA8888 contract is identical on every path. AUTO falls back per file
  (no device, unsupported codec, a per-frame software frame); REQUIRE fails
  closed. The convert=false drop-run reads pts/geometry off the raw frame
  with NO transfer, so seeks stay cheap on the hw path too. ABI:
  AVCodecContext.get_format/hw_device_ctx/opaque and AVCodecHWConfig, from a
  re-run of tools/layout-oracle.c. The acceptance suite (VideoDecoderHwTest)
  is gated behind SKINEMA_TEST_HWACCEL=1 so a GPU-less CI, and macOS's
  always-present VideoToolbox, are not silently exercised on a path this
  change cannot see. (The macOS row has since opted in on purpose: its
  VideoToolbox device opens and decodes in software, which exercises the
  negotiation and the fallback, and build.yml says which cases that leaves
  skipped.)

  Corrected 2026-08-18, and the correction is the lesson: the surface to
  negotiate for was scoped to the thread that opened the file, and a
  frame-threaded decoder negotiates on a worker of its own, where a
  thread-scoped value is absent, so get_format fell through to the software
  entry and the GPU was never used, on any platform, from the day this landed
  beside `threads=auto`. Nothing caught it because every signal in reach,
  `hardwareActive`, the pts grid, the pixels, reports the REQUEST or a
  result software decode produces identically; only the decoded frame's own
  pixel format distinguishes the two, and nothing looked at it. The target now
  rides AVCodecContext.opaque, which libav leaves alone and frame threading
  copies into each worker context, and the suite asserts the frame's format
  against the surface a device was opened for. Verified on a shipped bundle
  (skinema-natives 9.0.1-1, full tier, linux-x64) against real VAAPI: frames
  arrive as AV_PIX_FMT_VAAPI and download through av_hwframe_transfer_data,
  which closes this milestone's bundle-pending note, since the trimmed natives do
  carry the platform hwaccels (VAAPI adds a libva system dependency on Linux,
  like fontconfig). NVDEC/NVENC/QSV/AMF and zero-copy GPU->Skiko interop are
  deferred.

  Corrected again 2026-09-27, for a narrower reason with the same shape: the
  device was offered only the decoder software decode uses, and for AV1
  (libdav1d) and 8-bit VP8/VP9 (libvpx) that decoder is a library wrapper
  with no hardware config. So AUTO never engaged the GPU for those codecs,
  although the Linux and Windows bundles carry av1 and vp9 hwaccels and the
  macOS bundle a vp9 one. The report was honest (`hardwareActive` false), and
  nobody read it for those files. A 4K AV1 clip measured the cost: 4.2 cores
  for playback in the Compose demo, where the Iris Xe video engine decodes
  the same stream at about 5% of its capacity. The device is now offered
  FFmpeg's own decoder beside the software one, except for a stream tagged
  with webm alpha, which only libvpx reads.

  That change has a consequence of its own. The native AV1 decoder has no
  software path: whenever its hwaccel cannot initialise for a stream the
  device accepted (a GPU with no AV1 decode, which is every Intel before
  Gen12, AMD before RDNA2 and a Windows machine on the WARP adapter, or a
  profile or size the driver refuses), the first packet fails with ENOSYS
  instead of decoding on in software. Measured for 4:4:4, for a width past
  the driver's limit and after a seek: one packet consumed each time. AUTO
  therefore moves to libdav1d and replays the packets the refused decoder
  was sent, so nothing is read twice and a source that cannot seek loses
  nothing. REQUIRE fails. The first version of the fallback seeked back
  instead, which a forward-only source can answer by landing past the start.
  And because that refusal now comes at the first frame rather than at the
  open, `setSource` decodes the new file's first frame before it touches the
  sound or closes the old file: a file that opens and cannot give a picture
  is refused like one that will not open, where it used to fail the player.
  The old ROADMAP line saying the native AV1 decoder was "too slow for
  1080p" was the misreading behind all of it: that decoder is not slow, it
  cannot decode without a device.

  Corrected a third time 2026-12-25, twice over, both found by running files
  nobody had tried. A device can take a stream, initialise and then refuse
  every picture, as an Intel GPU does with a 4:4:4 JPEG over VAAPI. avcodec
  asks for a format again only when the initialisation fails, so the error
  came out and AUTO failed the file. The fallback built for native AV1 covers
  every decoder now, the one software decode uses included. And `threads=auto`
  had no business on a device. Frame threads run ahead of the frames handed
  out, the one that meets a change of size destroys the driver's context, and
  synchronising a frame decoded in it reads freed memory: a segfault that
  took the process, found on a TS whose picture changes size. It hid because
  it needs a reader slower than the decoder and a stretch longer than the
  threads are ahead. A plain decode loop in C ran 3600 passes clean, and the
  first test written for it passed with the defect in place. A device context
  asks for slice threads now, and a stream that turns out to decode in
  software is opened again with all of them. A third, smaller one: a 4:2:0
  JPEG with an odd side came off the same driver stretched by a pixel. It was
  first written down as the driver's own and only avoidable by decoding on the
  CPU, because the ffmpeg CLI shows it too. Asking why VP9 at the same sizes was
  right led to the surface, which is made a pixel larger now.

  Corrected a fourth time the same day, by a tester who was handed the third
  correction and asked to break it. The worst of what came back is FFmpeg's:
  9.1's AV1 decoder looks at the pixel format alone when it decides whether to
  keep its hwaccel, so a file that grows decodes into surfaces of the smaller
  size, and the Iris Xe reset its video engine five times over one. The rest was
  ours. Slice threads had cut the reads from a destroyed context from 63 in 160
  pictures to 14 and not to none, since reordered pictures come out after the
  change whatever the threads. The move to software after three lost pictures
  put a new decoder between two keyframes, where dav1d and libvpx answer with an
  error and the player failed. `hardwareActive` latched to false for good. And a
  VP9 file in RGB came down as YUV. What the four share is that a context was
  asked to outlive the pictures it was made for. So the shape of each keyframe
  is read off its packet now, by libavcodec's parser, and a change of it ends the
  context and starts another as an open would. A takeover goes back to the
  keyframe before and skips what was shown.

  The method is worth keeping. The tester wrote a VA driver that decodes nothing
  and keeps books, on contexts, surfaces and what is read after what was freed,
  and refuses calls on demand. It counts every time what a real driver answers
  with a crash on some runs and not on others, and nothing reaches the GPU of
  the machine.

  Corrected a fifth time 2026-12-28, in the natives and not in the code. The
  first report from a Windows machine with a graphics card had every picture
  right, every surface DXVA2's and AV1 on the CPU. FFmpeg has two hwaccels a
  codec for D3D11VA: a decoder lists D3D11 surfaces under `*_d3d11va` and takes
  a device under `*_d3d11va2`, and the build enabled the first alone, from the
  day this landed. The build script had checked that what it asked for was on,
  the manifest listed it, and a type of device no decoder takes is passed over
  on the way to the next, so nothing said a word. The decoders of a fresh bundle
  are now asked which devices they take (the `hwaccel` capability, in
  natives.yml), and the graphics card check goes by each way apart. The bundles
  up to 9.1-1 offer DXVA2 alone.

  Then a Windows laptop with two cards ran the check on each of them, an
  integrated AMD Radeon and an RTX 3050 Ti, and it did not come out as expected.
  Both ways took the same clips on either card, and every picture was the CPU's
  to the last bit. AV1 was a matter of the card and not of the way to it: the
  RTX took it through DXVA2 as well, the Radeon by neither. A picture through
  D3D11VA took 2 to 21 % longer on the Radeon and 72 % where the size changes,
  and between 3 % less and 12 % more on the RTX, one run each. So D3D11VA, first
  in the order since this landed, goes second, and stands in where DXVA2 does
  not open. Natives are not released for its sake.

  Two cards had their Linux half too. FFmpeg opens the first render node and
  stops there, so where that card had no VAAPI driver behind it every file was
  decoded on the CPU, and `h264_vaapi` refused to write, beside a card that does
  both. The nodes are now asked in turn where the default does not open, for the
  decoder and for a writer nobody named a device for. A system FFmpeg with CUDA
  in it is affected as well: VAAPI on the second card now comes before CUDA on
  the first, as it does everywhere else in the order.

  Building those natives found that none could be built. Taking the Intel mac
  out of the script had left a backslash in front of eight build commands, and
  the first of them failed in silence, inside a subshell whose `|| exit 1` turns
  `set -e` off. The published bundles were built before that. A script that
  runs once in a release has nothing else to try it, so a change to it is not
  done until a dry run of natives.yml is green.

- **M12 (software encode + mux): DONE, 2026-06-22, and the bundle followed in M16/M18.**
  The push-side inverse of the decode pipeline. `MediaWriter`
  (dev.hivens.skinema.encode) takes a `VideoEncodeConfig` (encoder name,
  geometry, fps, bitrate, private options), opens the muxer inferred from the
  output extension, and accepts RGBA8888 frames, reverse-swscaled to
  YUV420P, encoded and interleaved into the container, with `finish` draining
  the encoder and writing the trailer. One confined Arena on the calling
  thread; fail-closed (an unknown encoder or any libav refusal throws and
  leaves nothing allocated). GLOBAL_HEADER is set when the muxer wants it,
  and codec-private options (crf, preset) go through av_opt_set with
  SEARCH_CHILDREN. The codec time_base is microseconds (VFR-friendly);
  packets rescale by hand to the muxer's stream time_base, since av_rescale_q
  would pass AVRational by value and the bindings avoid that. New bindings:
  the encode half (avcodec_find_encoder_by_name / send_frame / receive_packet
  / parameters_from_context, av_frame_make_writable) and the avformat output
  half (alloc_output_context2, new_stream, avio_open/closep, write_header,
  interleaved_write_frame, write_trailer, free_context); ABI for the
  AVCodecContext write fields, AVOutputFormat.flags, AVStream.index and the
  packet/format pointers from the oracle. Audio rides the same writer: an
  optional `AudioEncodeConfig` adds a second stream, interleaved S16LE
  stereo reverse-swresampled to the encoder's planar format and chunked to
  its frame_size, both streams interleaved by the muxer, both encoders
  drained at finish. Audio encoders (native AAC, libopus, FLAC) are
  LGPL/BSD, so sound needs NO GPL; it reuses the existing swresample
  bindings, and only the AVCodecContext audio write fields plus
  AV_SAMPLE_FMT_FLTP joined the ABI. Validated by semantic round-trips: ten
  RGBA frames -> libx264/mp4 decoded back (frame count, a solid colour
  within yuv tolerance), and a video+audio file -> libx264+aac decoded back
  through BOTH VideoDecoder and AudioDecoder (MediaWriterTest, gated on the
  loaded libav carrying the encoder, so a decode-only bundle skips).
  The trimmed-bundle encoder build landed as M16 and the licence rewrite
  shipped with it, so a shipped bundle runs MediaWriter rather than only a
  full system FFmpeg. What that leaves is named in M16: SVT-AV1 and libopus
  are still absent, so the writer's AV1 and Opus paths have no encoder to
  reach outside a system build.

- **M13 (GPU encode): DONE, 2026-06-30.** MediaWriter drives a hardware
  encoder on the GPU without a new class: a named encoder ("h264_vaapi",
  "hevc_vaapi") is recognized through avcodec_get_hw_config, where the first config
  that takes an AVHWFramesContext gives the surface format and device type, the
  SAME detection for VAAPI, QSV or an NVENC cuda pool, so a future backend
  needs only its encoder enabled in the build, no code here. For a hw encoder
  the writer opens the device (av_hwdevice_ctx_create, an optional
  VideoEncodeConfig `device` names a VAAPI render node), builds a surface pool
  (av_hwframe_ctx_alloc/init, sw_format NV12, a fixed initial_pool_size), sets
  the codec's pix_fmt to the hw surface and attaches hw_frames_ctx. Each frame
  reverse-swscales RGBA -> NV12 into a staging frame, draws a fresh surface
  (av_hwframe_get_buffer), uploads it (av_hwframe_transfer_data) and encodes
  that; the software path is unchanged (RGBA -> YUV420P, sent directly). Hw
  encode is fail-closed: a device that will not open or an upload the driver
  refuses throws, NO silent software fallback (the codec name is the explicit
  request); teardown unrefs the pool and device after the codec drops its own
  refs and frees the GPU frame. New bindings: av_hwframe_ctx_alloc/init,
  av_hwframe_get_buffer and a named-device av_hwdevice_ctx_create, reusing
  M11's device/transfer/get_hw_config surface. ABI from a re-run of
  tools/layout-oracle.c: AVCodecContext.hw_frames_ctx, the AVHWFramesContext
  struct (format/sw_format/width/height/initial_pool_size), AVBufferRef.data,
  AV_PIX_FMT_NV12 and the HW_FRAMES_CTX method bit. Licensing: the VAAPI
  encoder lives in the GPU driver (Mesa/iHD), so it is LGPL, and build-natives.sh
  decouples the GPL flip from "has any encoder" so only x264/x265 set it, and a
  new `enc-vaapi` feature enables h264_vaapi/hevc_vaapi (plus the muxers and
  native aac/flac) with NO --enable-gpl. It rides the decode and full tiers
  (Linux only, a no-op elsewhere, since NVENC/QSV/AMF/VideoToolbox need extra SDKs
  and stay a follow-up), giving GPU H.264/HEVC output in an LGPL bundle.
  Validated end to end on real VAAPI (an Intel Iris Xe dev box): RGBA frames ->
  h264_vaapi/mp4 decoded back, solid colour within tolerance (MediaWriterHwTest,
  gated behind SKINEMA_TEST_HWENC=1 so a GPU-less CI cannot run it); a
  fail-closed test (an unusable render node throws, no file left) runs without a
  GPU. The trimmed enc-vaapi bundle builds LGPL-clean (CONFIG_GPL 0, the
  h264_vaapi/hevc_vaapi encoders in libavcodec, only the LGPL licence text
  shipped). PENDING: like M11's hwaccel, the natives.yml enc-vaapi build is
  UNVALIDATED on a real GPU in CI (no GPU runners, issue #29); the other
  backends are a build-flag-plus-verification round each on their hardware.

- **M14 (transcode): DONE, 2026-08-20, recording NOT built.** `Transcoder`
  joins the two halves that had existed separately: it reads a file through
  the decode side and writes another through `MediaWriter`. It is a class
  here rather than a snippet in the guide because the join carries two traps
  a consumer cannot see from outside, and both are timing. ONE ORIGIN: the
  writer times video by the timestamp it is handed and audio by a running
  sample count from the first sample pushed, so a source whose sound starts
  after its picture would come out with the tracks shifted apart; the gap is
  padded with silence. ONE CADENCE: the muxer interleaves by timestamp and
  holds one stream's packets until the other catches up, so pushing a whole
  track and then the other queues the first in native memory without bound --
  both go in timestamp order, a chunk at a time, audio leading. Geometry
  comes from the source rather than the config (this converts a file, it does
  not resize one) and a source that changes geometry mid-stream is refused
  rather than written into a stream opened at the first frame's size.
  Rotation is APPLIED rather than carried, because the writer has no
  orientation tag and a silently sideways file is the worse answer. What it
  deliberately does NOT do is copy streams: every frame leaves the decoder as
  RGBA and enters the encoder as RGBA, two swscale passes and a chroma
  generation apiece. That is stated in the class and the guide rather than
  hidden, because a caller who already has the codec they want is better served by
  not decoding at all, and that is the thing this cannot do. `cancel()` stops
  at the next frame and still writes the trailer, so a cancelled run leaves a
  shorter file that plays rather than a broken one. The other half of M10's
  fourth step, RECORDING, is not built: nothing here captures a live source,
  and `--disable-network` plus the absent capture devices (`--disable-avdevice`)
  mean it would be a new subsystem rather than a wiring job.

- **M15 (custom AVIO input, the streaming primitive, 2026-06-23).** VideoDecoder
  gains `open(MediaSource)` beside `open(Path)`: a public `MediaSource`
  (read/seek/size) lets a consumer feed bytes (segments, a download, memory)
  and the demuxer pulls them through a custom AVIOContext. read/seek are FFM
  upcalls bound per-source (`AvioSource`), the project's second and third
  logic-bearing upcalls after get_format; the av_malloc'd bounce buffer is
  freed by hand after avformat_close_input (avio_context_free leaves it). The
  open path was refactored to share its tail (`openVideo`) between the Path and
  MediaSource entries. `--disable-network` is untouched: skinema still performs
  no I/O of its own; every byte comes from the consumer. This is the primitive
  the streaming companion needs, and ABR/HLS/DASH live in that separate library,
  not the decoder. Validated by decoding a file through a MediaSource (matching
  the path decode frame for frame) on both a seekable in-memory source and a
  forward-only one (the live-stream shape). AudioDecoder gained the same seam
  (`openOrNull(MediaSource)`), so audio-only streams such as a music-radio feed
  play through it, validated the same way (chunk grid match, plus the
  no-audio null path still releasing the avio context). A VideoPlayer entry
  point is the remaining piece and a deeper design: a player runs SEPARATE
  video and audio demuxers, so one byte stream cannot feed both, and it needs a
  `() -> MediaSource` factory (a fresh reader per decoder; fine for a
  buffered/seekable source, not a forkable live one) or a single unified
  demux. That decision belongs with the streaming consumer.

- **M16 (GPL encode bundle): DONE, and the series closed in M18, 2026-06-23.** The trimmed natives flip to `--enable-gpl` and gain the x264
  H.264 encoder (static, folded in like dav1d/libvpx, so no runtime
  dependency), the libx264/aac/flac encoders and the mov/mp4/matroska/webm
  muxers, so a SHIPPED bundle runs MediaWriter, not only a full system
  FFmpeg. README and section 10 are rewritten for the GPL bundle (skinema
  stays Apache; a decode-only consumer can ship its own LGPL FFmpeg). The
  series is incremental by cross-build risk: x264 is autotools + nasm (no
  cmake); the cmake encoders (x265, SVT-AV1) and libopus follow, each its own
  round (and x265/SVT-AV1 add cmake to the CI image). The MediaWriter encode
  test stops skipping once the bundle carries libx264, so the natives
  acceptance suite exercises encode on metal.

  x265 landed on every platform once issue #22 was answered: x265 4.1 sets
  pre-3.5 cmake policies to OLD, which cmake 4.x refuses outright, so the
  build patches those policy lines out of x265's own CMakeLists before
  configuring rather than pinning an old cmake into three CI images.

- **M17 (natives on their own version line, 2026-07-15).** `skinema-natives`
  stops riding the library's version and publishes as `<ffmpeg>-<revision>`
  (`nativesVersion` in gradle.properties, first cut `8.1.1-1`); a library
  release runs `publishLibraries` and ships core/skiko/compose only, since the bare
  `publishToMavenCentral` swept the bundles in with them. Forced by Maven
  Central's publishing limits: free publishing is capped per organization at
  ~78 MB of release size a month (plus ~1167 files and 7 releases, the 90th
  percentile of all publishers), hard-enforced from 2026-08-11. dev.hivens ran
  287.9 MiB in June and 317.8 MiB in the first six days of July: 369% and 407%
  of the size cap, June also over on files (1990). The overage is one artifact.
  The 24 tier/platform bundles are ~211 MiB per release; everything else in the
  namespace (core, skiko, compose, libtray, libnotify, libvault) is ~0.4 MiB
  together. Nearly all of it bought nothing: versioning the bundles with the
  library republished all 18 even when the bytes were identical. 0.6.0 -> 0.6.1
  changed 0 of 18 (a swscale fix that lives in Kotlin; 158 MiB re-uploaded for
  nothing) and 0.6.1 -> 0.6.2 changed 6 of 18 (the Windows liblzma repack, since the
  12 linux/macos jars were byte-identical), both checkable against the `.sha1`
  files on repo1. Decoupled, a release that leaves the bundles alone costs
  ~0.4 MiB. What this does NOT fix: a release that does change them still costs
  ~211 MiB that month, ~2x the free cap, because the matrix is real: 8
  platforms x 3 licence tiers, and trimming it means dropping platforms or the
  LGPL-only tiers, which is what those tiers exist for. That residue is the
  exemption request to central-support, and it is the whole ask: ~0 most months,
  ~211 MiB when FFmpeg is re-rolled. Granularity considered and rejected:
  per-platform artifactIds (`skinema-natives-linux-x64` and friends, each on its
  own version) would have made the Windows-only repack cost 66 MiB and slipped
  under the cap, but it splits the namespace into eight artifacts whose versions
  drift apart in the consumer's build file, and a new FFmpeg pin, the ordinary
  reason bundles change, touches every platform and costs the same 211 MiB
  either way.

- **M18 (the LGPL tier learns to write, 2026-08-27).** The licence line was
  drawn in the wrong place. `full` was "the tier that encodes" and `decode`
  "the tier that plays", so a consumer who needed to write a file took on GPL
  whether or not the codec they actually wanted was GPL. Two BSD encoders move
  the line to where it belongs: SVT-AV1 (`enc-av1`) and libopus (`enc-opus`)
  are built static and folded in like x264, add no GPL surface, and therefore
  ride `decode` as well as `full`, the argument `enc-vaapi` already made in
  M13. What `full` buys is now specifically SOFTWARE H.264 and HEVC, which is
  what x264 and x265 are.

  The tier placement was decided on a measurement rather than an estimate,
  because the estimate was wrong: a decode bundle grows **+3.4 MiB compressed**
  (3.2 -> 6.6 on the comparison build), +7.9 MiB unpacked, libavcodec 4.5 ->
  12.0 MiB. The first guess had been +5 to +7 compressed.

  Both dependencies are pinned from two hosts, and the two cases differ.
  libopus publishes a release tarball that is byte-identical from xiph and from
  the GitHub release, so one digest covers both. SVT-AV1 publishes no release
  tarball at all, only GitLab's on-demand archive, the same shape that took
  dav1d and x264 down mid-matrix, so the second source is GitHub's mirror,
  both hosts GENERATE an archive, and the two differ in bytes and root name
  while extracting to the same 1292 files. Both digests are recorded and the
  directory is normalised after unpacking. FFmpeg 9.1's wrapper carries
  explicit `SVT_AV1_CHECK_VERSION(4, 0, 0)` branches, so 4.x is the line it was
  written against; configure's `>= 0.9.0` is not the version to read that from.

  The muxers gained the three audio-only containers, and `MediaWriter` gained a
  second entry point to fill them: `open(path, audio)` beside
  `open(path, video, audio)`. An overload rather than a nullable video
  parameter, so a writer with no streams at all cannot be asked for: each
  overload requires one and `open(path, null)` does not compile. `writeFrame`
  on an audio-only writer is refused by name, the way `writeAudio` already
  refuses on one opened without sound.

  The write surface is advertised in a table of its own now and checked against
  the bundle's manifest by the same script the read side uses, which took the
  section and the claim floor as arguments. The reason is the one that produced
  the read-side check: an encoder can go missing exactly as quietly as the
  mov_text decoder did.

  One lesson worth keeping, because it cost a dispatch: the feature list per
  tier was declared in `build-natives.sh` AND in `natives.yml`. Adding the two
  encoders to the script alone failed all eight platforms in fifteen seconds --
  the script refuses when a FEATURES it is handed disagrees with its TIER. The
  guard worked; the second declaration should not have existed, and the
  workflow now passes TIER and lets the script decide.

- **M19 (the borrow rule, and the things the library did without saying so,
  2026-08-29).** One defect class and one audit, and they turned out to be the
  same subject: a library that behaves correctly and does not say what it is
  doing is a library a consumer builds the wrong thing against.

  `VideoFrameImage` retired every superseded Skia image into a queue that only
  `reclaim` drained. A caller who never called it got no error, no ceiling and
  no signal beyond process size, since the queue holds a strong reference, so the
  images were neither freed nor collectable and a heap profiler shows none of
  it. Measured at 1080p: two hundred frames took resident memory from 250 MB to
  1796 MB, and one `reclaim` returned it to 245. A warning was added first and
  was not enough, which is what issue #65 said: it made the mistake visible
  rather than impossible.

  What could not be closed eagerly was real, since the drawing thread may still
  be painting and only it knows when it is done, but it can only be painting
  with the one it took most recently. Reading `image` records that one, and a
  publish frees every superseded image except it. **One live borrow per side**,
  and native memory bounded whatever the caller does. `reclaim` stays and stops
  being a correctness requirement.

  Two things about the shape are worth keeping. The issue proposed keying this
  on the getter alone, which is unsound in the direction the tests already
  covered: `update` returns the image too, so a single-threaded caller holds one
  the getter never issued. And recording the publish as well, the other way
  round, is redundant rather than harmless, because the value `update` returns IS the
  current image and the current image is never among the retired ones, so the
  bound is ONE superseded frame, not two. That was found by re-deriving the
  invariant rather than by testing, and it removed a field.

  `SubtitleOverlayImage` closed on the spot, which quietly made its `update` the
  drawing thread's alone, while the compose guide tells you, correctly, to
  raster FRAMES off that thread. A consumer generalising from one sibling to the
  other frees overlay pixels under a draw: a native crash, not a wrong picture.
  It answers the same way now. Its `close` deliberately does not follow: on the
  frame holder that is a teardown, here it is also how subtitles are turned off,
  so it frees what is held and leaves the object usable and a re-selection
  publishes again. The Compose surface relies on exactly that.

  The API gained the two openings a consumer could not build from outside,
  because both live in the window between the constructor returning and the
  player getting going. `startPaused` settles Paused directly, never through
  Playing, since the pacer is running by then and the transient would be
  observable, and commits the first frame FORCED, the way a landing is,
  because a paused start that showed nothing is a black rectangle. `volume` is
  on the line before the first sample: the audio thread opens the device and
  writes its first chunk on its own schedule, so a `setVolume` after the
  constructor has already lost.

  Its other half was a defect. A line starts at whatever gain the device gives
  it and nothing put the volume back, so a muted player came back at FULL the
  moment anything reopened one, a track switch or a device-loss recovery,
  which is the worse of the two because nobody asked for it. The pipeline holds
  the value now and applies it inside `openLine`. Kept there rather than in the
  sink because the sink is a seam a consumer implements, and remembering a value
  across a reopen it does not control is not a rule worth handing them.

  `setSubtitleCanvasSize` was not idempotent, whatever its unchanged arguments
  suggested: it queued unconditionally and the size was compared on the subtitle
  thread, after that thread had been woken to read the command. A consumer
  posting from its draw loop, the natural place, since the displayed rect is
  known there, handed an unbounded queue sixty announcements a second, and a
  pump that reads a non-empty queue as work pending refills a packet at a time
  and never reaches its own render cadence. The guard moved to the caller's
  side, where every caller gets it; the surface's private copy of the same rule
  went with it, because a second place holding one rule is the place a consumer
  cannot see.

  Device-loss recovery gained the shutter the writes already keep. It reads the
  close flag once per attempt and a decoder seek sits between that read and the
  reopen, so on a slow source the window is milliseconds: long enough to open a
  sink the caller had already been told it had back. Opening is not a write, but
  it reaches into the same object and `open()` starts it by contract.

  The audit found two documented claims that were FALSE, which is worse than
  silence. "The pump does not stop for a consumer that stops polling" had been
  true until the player learned to notice an unread mailbox, so the behaviour
  contract promised a burned core behind a hidden window. And the overlay holder
  claimed to follow the frame holder's discipline while following the opposite
  one. The silences were ordinary and expensive: the `sink` parameter carried no
  documentation at all despite being the seam a consumer's own audio stack
  arrives through (and is ignored entirely with `audio = false`);
  `WhenUnwatched.Freeze` stops the timeline with a real pause, so `state` reads
  Paused without anyone having asked; `positionNanos()` is deliberately not
  clamped to `durationNanos`, so a progress bar can read past its own end;
  encode geometry must be EVEN and the argument checks raise
  `IllegalArgumentException`, which the `catch (e: LibavException)` the guide
  recommends does not see; and the threading note listed the wrong methods as
  the ones that skip the decode thread.

  The lesson worth carrying: every one of those was found by reading the code
  against its own documentation rather than by a test failing. A test asserts
  what someone thought to assert. A document that has drifted from the code
  asserts nothing at all, and a consumer believes it.

- **M20 (closed captions, and the path that is not a stream, 2026-08-29).**
  Issue #11 tracked three formats and they turned out to be three different
  answers. DVB shipped with the subtitle work and the issue had simply gone
  stale on it. TTML is not reachable: FFmpeg 9.1 has a TTML encoder and
  muxer and NO decoder, so reading one would mean an XML parser and a text
  layout of our own rather than a whitelist entry, a subsystem, for a format
  the consumer's inputs do not contain. CEA-608/708 is the one that was worth
  building, and the issue's own note said why it would be different: it rides
  inside the video bitstream rather than beside it.

  So the whitelist entry is one decoder, `ccaption`, with no demuxer and no
  parser. The h264 and hevc decoders extract A53 SEI unconditionally, as core
  behaviour rather than a build option, and hang it off each decoded frame, so what
  the bundle has to carry is only the thing that turns those bytes into cues.
  It selects the ASS infrastructure the text tracks already bring and emits
  ASS, so the render path is the one that exists. Its capability is named
  separately (`cea608`) for the reason dvbsub's is: a bundle built before it is
  a legal bundle, and folding it into the subtitle contract would turn "older
  than this" into a red row everywhere subtitles are mandatory.

  **The fixture is the part with no precedent.** Every other fixture here is
  generated by the ffmpeg CLI, and this one cannot be: FFmpeg has no CEA-608
  encoder anywhere, so there is no path from a command line to a file with
  captions in it. The generator writes the bytes into an x264 bitstream itself
  -- A53 user data in its registered ITU-T T.35 form, cc_data triplets on
  field one, odd parity where the format checks it, emulation prevention over
  the payload, and the SEI placed before the coded picture it belongs to. It
  is verified by something that is not it: the test reads the result back
  through FFmpeg's own caption path (the movie filter's subcc output), so a
  fixture only this code agrees with fails. Mutation-checked against three
  things the format itself checks (parity, the ATSC identifier, and
  process_cc_data_flag), each of which leaves FFmpeg reading nothing.

  Discovery is LAZY, and that is a decision rather than an omission. No
  container can be asked whether a file has captions, so the track appears
  when the first payload is seen and never otherwise. The alternatives were
  both worse: probing N frames at open charges every file for a feature almost
  none of them have and still cannot promise anything, since captions may
  start later than the probe; offering the track for every H.264 file
  advertises something that would render an empty screen. The shape it does
  take is the one `durationNanos` already takes on an animated webp.

  The pipeline grew a mode rather than a sibling. A caption session opens no
  format context, seeks no demuxer and has no horizon: the decode thread
  hands payloads over and paces it by construction. The queue between them is
  bounded and DROPPING, because the producer is the thread that paces the
  picture and a subtitle side that fell behind must never become back-pressure
  on it. A reposition flushes instead of seeking, since a preroll cannot
  replay what was never in a container.

  Two things the round cost that are worth keeping. The first full natives
  matrix since three merges found the core tier's skip ceiling stale, which is the
  backstop working as designed, saying a suite had gone quieter than the
  tier's shape explained, because the shape had changed. And behind it sat a
  RACY test of mine: the canvas-announcement test asserted a caller-side
  property while depending on the pipeline being alive, which on a tier with no
  subtitle decoder it never is. It won that race on every linux row and lost on
  macos-arm64, reporting a working deduplication as broken. Gated on subtitles
  now, and asserting liveness out loud so a dead pipeline says so rather than
  making someone read a CI log.

- **M21 (the window redraws when there is something new, 2026-09-28).**
  `VideoSurface` and `rememberPlayerState` each polled the player on every
  Compose frame, and a `withFrameNanos` loop is a frame asked for on every
  refresh. So the window redrew at the display's rate whatever the file's: a
  24 fps clip on a 240 Hz screen drew ten times per picture, and the state
  helper alone kept a paused player's window redrawing, for a spinner. The
  poll was left from the timing model this section's header describes, where
  the UI decided which frame was due. Since M6 the pacer decides, and the UI
  only has to hear that it did.

  Core gained `changeCount` and a blocking `awaitChange(since, timeout)`, the
  idiom `FrameQueue` already uses between its own threads. The count moves on
  a frame published, a subtitle overlay published (a dying pipeline's clear
  included), a subtitle track selected or dropped, a state change and a
  refused `setSource`. It is still a poll rather than a notification
  callback, which keeps M1's decision: no coroutines in core, and the player
  calls a consumer's code only through what the consumer handed it (a sink, a
  clock). `publishState` now checks and writes under the same monitor, which
  also closes an older gap: the pacer's `Failed` could land between the
  decode thread's check and its write and be written over.

  The Compose side waits from a view of the IO pool with a limit of its own,
  interruptibly. On `Dispatchers.IO` itself each surface and state helper
  would hold one of its 64 threads for as long as it lives, and a few dozen
  player cells would starve the application's own I/O. The surface's loop
  ends on `Failed` as well as `Closed`, since neither publishes again.

  The frame clock keeps one job, and it is the delicate part. The surface
  takes a picture only after the window has drawn the previous one, waiting
  for that draw with `withFrameNanos` right after invalidating. The wait
  costs no frame of its own, since the invalidation asked for that frame
  already (checked against the Compose 1.12 sources: the awaiter and the draw
  invalidation reach the same render). So a window that stops drawing stops
  the surface taking pictures. After each draw one take is allowed with
  nothing new behind it, because a player frozen for an unwatched window only
  comes back on a take.

  Measured on the Compose demo, window 2548x1383 on a 210 Hz display. 4K AV1
  at 30 fps decoded on the CPU: 100 to 110 redraws a second became 39 to 40,
  the process went from 4.4 to 3.2 cores, and the GPU's render engine from 22
  to 13 percent. 1080p at 24 and at 60 fps: 33 and 69 redraws a second. So
  the surface draws once per picture, and the constant nine a second on top
  of every rate are the demo's own controls, its position text among them.

  One thing this does not fix, and the old surface did not either. Whether a
  window nobody can see stops drawing is the platform's call. Measured, an
  XWayland window moved to a Hyprland workspace that is not on screen still
  draws once a second: the surface then reads about once a second, under the
  two-second silence the unwatched notice waits for, and the decoder runs on
  for nobody. The old surface measured the same, one redraw a second and the
  decoder busy. Skiko's Metal renderer, by its source, keeps drawing a window
  behind others a few times a second, which has the same effect on macOS.
  Until the notice is judged on something other than a silence, which is its
  own change in core, `setPresenting` is the way for a consumer that knows.
  An earlier reading of that measurement took it for a window that never
  drew at all, and the first version of this entry said so. The redraw
  counter it rested on showed one a second, not zero. (Answered in M22: the
  surface judges its window by how long a frame takes and reports it, and
  the take after each draw is no longer what revives a surface's player.)

  Tested on both sides of the seam: the count's wakes (a frame, a state
  change, a refused switch, a subtitle track selected and dropped), timeout
  and interrupt in core, and in Compose that a paused surface and the state
  helper ask for no frames, that a playing surface asks for frames at the
  file's rate rather than the caller's, and that a surface nobody draws still
  lets the player notice and comes back when drawn. The frame checks apply
  pending snapshot changes first, so an invalidation made by writing state is
  seen too. The first three Compose tests fail against the polling surface.

  A surface that comes back was found empty later (2026-12-25), and the
  polling one had been too. The mailbox hands a frame out once, a surface that
  returns to the layout is a new reader, and a player that is paused or at its
  end publishes no other frame, so a tab switched away from and back showed
  nothing until something played. Keeping the frame in the surface was no way
  out, since what leaves the composition takes its state along, and neither was
  publishing it again, which needs a copy or the slot the reader holds. That
  slot is the answer: the producer stays out of it until the next take, so the
  frame is whole in it, and `offerAgain` lets it be taken once more. The
  subtitle overlay goes with it. A frame holder asks on its first take, so a
  painter of a consumer's own has this as well. On Android the image itself is
  lent a second time, and since two surfaces can hold it through a crossfade,
  loans are counted where they used to be a set.

- **M22: a hidden window is noticed, and the sound decides what stops
  (2026-09-28).** M21 left the case it named open: a window the platform
  keeps drawing slowly while nobody can see it reads the mailbox often
  enough that the unwatched notice never fires. Measured on the 4K AV1 demo
  moved to a Hyprland workspace that is not on screen, the decoder ran on at
  2 to 3 cores for a window drawing once a second.

  What reaches a Compose window was measured before anything was designed,
  with a probe printing every AWT window event, the lifecycle, `isShowing`,
  focus and the X11 window state once a second, through six scenarios under
  XWayland on Hyprland: on screen, the screen switched to another workspace,
  the window moved to an unseen one, a fullscreen window over it, a hidden
  special workspace, and back. `isShowing`, the lifecycle, iconify and
  `_NET_WM_STATE` said nothing in any of them. Focus is worse than nothing: a
  window moved to an unseen workspace keeps it, and a visible window on a
  second monitor loses it. The one thing that changed every time was the
  frame rate, from the display's to one or two a second. From the sources:
  Compose's lifecycle reflects only minimising and focus, Skiko's Metal
  renderer has occlusion from macOS but keeps it private and only slows to
  a frame per 300 ms, and its Direct3D and Windows GL renderers ask only
  `isShowing`, so a covered window on Windows most likely draws on at full
  speed. Nothing there reaches us but the frame timing, and no Skiko change
  is on the table.

  So the surface times its own frame requests. On screen an answer takes a
  refresh or two, hidden it takes about a second. An unbroken run of three
  slow answers lasting two seconds is a hidden window, so is one request
  left unanswered for four, and three quick answers in a row bring it back. Minimising comes from the lifecycle at once. While it thinks
  the window hidden the surface asks for frames of its own, because a player
  stopped for it publishes nothing and nothing else would ask, and a hidden
  window answers those at its own slow rate. The first version never fired
  on the real window: it restarted the count whenever a request followed an
  answer by more than the slow bound, meaning to skip idle stretches, and
  under XWayland the thread that answers sits in the buffer swap for the
  same second the answer took. Idle is now as long as the verdict's own wait.
  The headless tests could not have caught that, since nothing blocks there.

  The verdict reaches the player through a new `reportVisible`, not through
  `setPresenting`. The application's word has to outrank the renderer's (a
  surface must not revive a player the application sent to the tray), and a
  report has to switch the mailbox notice off while it stands, or the reads
  a hidden surface still makes would revive the player it just reported.
  Null withdraws it, which the surface does as it leaves the composition,
  so a player nothing draws any more is noticed the old way.

  What stops is now the sound's call, the way a browser treats a tab behind
  another. `WhenUnwatched.FollowSound` is the new default: a player that can
  be heard (a live line, volume above zero, track not finished) keeps its
  sound and stops only the picture, and a silent one pauses. `Freeze` and
  `KeepTime` stay as fixed answers. Two defects surfaced on the way, both in
  `KeepTime`, which the new default now reaches. The picture rejoined the
  clock with an inexact seek, which re-anchors the sound on the keyframe as
  well, so a listener heard up to a keyframe interval again. The rejoin now
  moves the decoder alone and lets the catch-up run do the rest. And the lap
  never turned while nobody watched, since only the fill loop turns it and a
  decoder nobody reads stands still: a looping file behind another window
  went silent at its end with the state still Playing. It now turns off the
  clock and the declared duration, the way a frameless lap does.

  Measured on the same demo, silent 4K AV1 on the CPU, window 2548x1383:
  visible 3.3 cores and 39 redraws a second, moved to the unseen workspace
  0.01 cores and one redraw a second, moved back 3.4 cores and 39 again,
  with the player pausing and resuming on its own. The audible path is
  covered by a test on the real audio pipeline, not by a live run.

  Tested: the rule on handed times, the measured second-apart pattern
  included. A surface drawn once a second and one not drawn at all, both
  taken for hidden and both revived. The report against reads and against
  `setPresenting`, and its withdrawal. The policy on a silent, a muted and an
  audible player. The rejoin leaving the clock and the sink alone. The lap
  turning and ending while hidden. Each new core behaviour was mutated out
  and its test failed, and the once-a-second surface test fails against the
  M21 surface.

  A read-only review in three parts (core, surface, documentation) found
  what the tests had not asked. Two return paths were wrong. A seek made
  while nobody watched leaves the sound's half queued, the clock reads
  pre-seek until it runs, and the rejoin read the clock: the picture went
  back ten seconds from the sound in the test built for it. And a player
  paused while hidden came back on the frame it had when it was hidden,
  because only a playing player rejoined. A third was a cost: every return
  jumped to the keyframe before the clock, so a short absence on a file
  with keyframes far apart went back up to a keyframe interval and decoded
  it all again. The rejoin now uses the intended position while the sound
  owes a seek, lands a paused player at the playhead, decodes forward when
  the picture is less than two seconds behind, and never shows a frame
  older than the one on screen when it does jump. On the surface side,
  every window reported itself hidden for a moment at startup, because a
  Compose window composes while its lifecycle is still CREATED, and one long
  answer was enough to call a window hidden. It now says nothing before the
  window has started once and wants a run of three slow answers. The test
  for the floor first passed with the floor removed: a scripted decoder is
  fast enough that the old frame was overwritten before a poll could see
  it, so the test now holds the decode after the keyframe.

  Measured again after those fixes, same demo and window: no report at
  startup other than the visible one, the hidden report 5.2 s after the
  window was moved to the unseen workspace (a run of three answers a second
  apart, as expected), 0.01 cores while hidden, and the visible report 0.06
  s after it was moved back, the player resuming on its own. The visible
  phase read 4.6 cores this time against 3.3 before, on the same code path.
  The machine's timing numbers drift over its uptime, and only the hidden
  floor is the measurement here.

  For consumers this is a change of behaviour and not only an addition: a
  player with sound on that paused when its window was hidden now plays its
  sound on. The guides say so and the release notes have to.

- **M23: Android, on the platform's own engine (decided 2026-10-31).** The
  primary consumer is getting an Android build, and on it the moving
  backgrounds, the pack banners and the video component draw nothing, while
  its music plays through a Media3 wiring of its own written in the
  meantime. The consumer wants one API on both platforms rather than two
  implementations to keep in step, so the charter grows a second platform.
  Recorded before any code, as M10 was, so the decisions below are not
  re-argued later.

  **The engine is Media3, not FFmpeg.** The core cannot run on ART at all:
  Android implements no `java.lang.foreign`, and every binding here is FFM.
  JNI would be acceptable on Android, so this is not a ruling against native
  code. It is that the phone already ships the better engine: MediaCodec
  decodes on dedicated hardware on every device, at a fraction of the power a
  software FFmpeg decode costs on the same battery, and Media3 (Apache-2.0,
  free) paces, syncs and renders on top of it. Porting the FFmpeg pipeline
  would buy format breadth the consumer's files do not need at a cost its
  users would feel. JNI stays available for a specific gap the platform
  cannot fill, decided gap by gap, because native code on Android is also
  bytes in an AAR counted against the Central quota (M17). The known
  candidates: animated WebP and APNG, libass-grade ASS styling, writing mkv,
  and the legacy containers MediaCodec has no extractor for. Until a real
  file needs one, each is a documented limitation rather than a native
  library.

  **One API, two engines, through Kotlin Multiplatform.** `skinema-core` and
  `skinema-compose` become multiplatform with a `jvm` target (the desktop,
  unchanged) and an `android` target. The shared source set is shared by two
  JVM-family targets only, so it keeps JDK types such as `Path` and
  `AutoCloseable`, which is what lets the consumer move its existing calls
  into shared code without rewriting them. The value types (state, tracks,
  chapters, the overlay, the PCM types, the encode configs, the exceptions)
  move there as they are. `VideoPlayer`, `VideoDecoder`, `AudioDecoder` and
  `MediaWriter` become `expect` classes, and the desktop `actual` of each is
  the existing class: the player is three thousand lines of concurrency with
  tests written against it, and leaving it in place beats routing forty
  members through a facade. `Transcoder` is already written against those
  four classes' public surface, so it moves to shared code and runs on both.

  Package names stay, `dev.hivens.skinema.libav` included, although nothing
  on Android is libav: renaming would break every consumer's imports for the
  sake of a word. The published coordinates stay for Gradle, which resolves
  the platform variant from module metadata. They do not stay for a Maven,
  sbt or Bazel build: those read the root POM, which for a multiplatform
  module carries no classes, and have to name `skinema-core-jvm` (and
  `skinema-compose-jvm`) instead. That is a break for those builds, so the
  release that carries the Android target bumps the minor digit rather than
  the patch, and the release notes and README have to say so. `skinema-skiko` stays desktop
  only, and `skinema-natives` is not touched: Android needs no bundle.

  **What a parameter cannot mean on Android, it says.** A consumer clock
  (`explicitClock`) is refused by name, because ExoPlayer takes no external
  media clock to sync video against. A VAAPI device path is ignored and
  documented as such. The FFmpeg encoder names are mapped onto MediaCodec
  types, and a codec the device has no encoder for is refused by name, as on
  the desktop. Family names (`h264`, `hevc`, `av1` and the audio set) become
  valid on both platforms, so shared code can ask for a codec without
  knowing which platform picks the encoder.

  The network guarantee carries over, though not by construction alone. The
  Android player is built on a file data source and the `MediaSource`
  adapter only, so no network data source is wired and the library needs no
  INTERNET permission. But Media3 does more by default than that suggests,
  and an earlier line here said it carried no telemetry, which was wrong. An
  ExoPlayer left to its defaults reports every playback session to the
  system's media metrics service (platform diagnostics, on from API 31), and
  its default bandwidth meter reads the network's country and watches the
  network type. Both are turned off where the player is built, the meter
  replaced by one that measures nothing (Media3 refuses its own no-op there).
  Its manifests also ask for ACCESS_NETWORK_STATE and WAKE_LOCK for features
  this library never turns on. They stay: removing them from a library's
  manifest removes them from every library merged after it, and an app whose
  WorkManager checks the network would then fail at run time. Both are normal
  permissions, granted without a prompt, and an app that wants them gone
  removes them in its own manifest. It also brings Guava and androidx, which
  the README says.

  The work runs in phases, each recorded below when it lands: the build
  restructure with no change in behaviour, the shared API, the Android
  decoders, the Android player, Compose, subtitles, writing, animated
  images, chapters, then CI and the documents. Acceptance is the consumer
  itself: its shared code playing backgrounds, banners and music through
  this API on a phone, with its own Media3 wiring deleted.

  The shared API is in place with the desktop as its only `actual`, and the
  suite runs the same tests it ran before. Two things the expect form costs
  are worth knowing before the Android side is written. `State.Failed`
  cannot be declared a data class in the expect: a data class needs
  property parameters and an expected constructor may not have them. So the
  expect declares a plain class and the desktop actual stays a data class,
  which keeps its equality and its `toString`. Every actual has to make the
  same choice, or `Failed` compares differently per platform. And the full
  contract KDoc stayed on the desktop actuals at first, with a short summary
  on each expect, because it was written against FFmpeg (JavaSound, libass,
  swresample) and rewriting it for two engines was worth doing once, when the
  Android behaviour it had to describe existed. Once the Android player,
  decoders and subtitles had landed it was done: the contract of
  `VideoPlayer`, `VideoDecoder` and `AudioDecoder` lives on the expect, worded
  for both platforms with each difference marked where it applies, which is
  what a consumer's shared code reads; the actuals keep what is about their
  own implementation. `MediaWriter` follows once its Android side exists.

  The Android decoders are in. `VideoDecoder` is the platform extractor and
  a MediaCodec decoder in buffer mode, with the RGBA conversion done on the
  CPU from the flexible YUV image the codec hands out. Done there rather
  than on the GPU because the colour handling is then ours: the declared
  matrix and range, BT.709 for HD that declares nothing, and HDR in P010
  through the same `ToneMapper` the desktop uses (moved to shared code
  unchanged), with no graphics context needed, so it runs on any thread and
  in a test. The player will not decode through it; it renders through
  Media3. `AudioDecoder` is the same pair for sound, and `convertLastAs`
  converts in Kotlin, since the platform decoders produce 16-bit or float and
  nothing in between. What these cannot give against the desktop's: closed
  captions (the codec in buffer mode hands out no A53 payload), chapters (the
  extractor reads none), and a `MediaSource` that cannot seek (the extractor
  reads by offset). `HwAccel` keeps its three meanings, so OFF is software
  decode on a phone too, which is the expensive answer there.

  The suite for them runs on a device: MediaCodec exists nowhere else.
  Fixtures are generated on the host by the ffmpeg CLI, as the desktop's
  are, and packaged into the test APK. Eighteen tests pass on a moto g84
  (Android 16). Mutation-checked, and one mutation survived for a reason
  worth keeping: forcing the untagged-HD fallback to BT.601 changed nothing,
  because Codec2 decoders fill in an untagged stream's colour aspects
  themselves, by resolution, with the same rule. The fallback is reached only
  on a decoder that reports nothing, so the rule is held by a test of its
  own rather than through a decode.

  The Android target configures only where an SDK exists, so every desktop
  run in CI passes `-Pskinema.android=false`: the Alpine container, the
  natives runners and the arm images carry none.

  The Android player is in, and the frame path it runs on was settled by
  measuring on the phone rather than by the plan, which had it wrong twice.
  Media3's effects pipeline into an `ImageReader` produced no frame at all
  and said nothing, most likely because a bare `Surface` gives it no output
  size. Rendering the codec straight into an RGBA `ImageReader` did deliver
  frames, and reading one on the CPU crashed the process with a SIGSEGV in
  the reader thread, on more than one file and with no stack the user build
  would show: those buffers belong to the vendor codec. What works is the
  classic shape. ExoPlayer renders into a `SurfaceTexture` on a GL thread of
  ours, and each frame is drawn into the window surface of an RGBA
  `ImageReader` whose images this library owns (`FrameBridge`). The GPU does
  the colour conversion and applies the transform the codec attached, so
  frames arrive already turned for display and `rotationDegrees` is zero on
  Android, which is what that property's contract asks for. An image's
  timestamp is the frame's release time, which `VideoFrameMetadataListener`
  maps back to its media time exactly. The first frame is released before the
  size the output is built from is known, so the bridge redraws it once the
  output exists, or a paused start would show a black rectangle.

  `KeepTime` disables the video track and re-enables it, and that was the
  riskiest assumption in the plan: measured, the picture comes back at the
  clock (hidden at 905 ms, shown at 1909 ms, first frame at 1933 ms). The
  context ExoPlayer needs arrives through a provider in the library's
  manifest that records the application context and answers nothing, so a
  consumer's shared code opens a player with no platform call;
  `AppContext.install` covers a consumer that removes it.

  A consumer's `PcmSink` plays through an adapter (`PcmSinkAudioSink`) that
  bridges two contracts that disagree: ExoPlayer wants a buffer handed over
  without blocking and the sink blocks in its write, from one thread. So a
  writer thread owns every call into the sink. Mutation-checking the first
  version found a real defect: with one queue, the writer held the next chunk
  waiting for playback to resume and the stop sat behind it, so a paused
  player's device played its buffer out instead of stopping. Control
  commands now have a queue of their own that always goes first. The shape is
  negotiated down `formatLadder` as on the desktop, and speed is applied with
  Sonic, pitch preserved.

  Thirty-seven device tests pass on the phone, every behavioural one
  mutation-checked. Subtitles on the Android player and HDR through the
  bridge are still to do; until their phases land the subtitle calls do
  nothing and say so.

  Compose is on both platforms. `VideoSurface`, `rememberPlayerState` and
  the sight tracker are shared code, and what differs is only how a frame is
  held and drawn: a public `VideoFrameHolder` (and an internal overlay
  holder), Skia images through `VideoFrameImage` on the desktop and the
  player's hardware frames on Android, lent by `acquireFrameBitmap` and
  wrapped as bitmaps with no copy. Rotation and the clip moved from Skia's
  canvas to Compose transforms, and the geometry to Compose's `Rect`. The
  holder is public because the consumer draws frames through a painter of its
  own, and that painter can now live in shared code too.

  Android's holder gives a frame back two draws after the one that used it,
  not one, because the render thread draws a recorded frame after the code
  that recorded it has moved on; the reader holds five images to cover it. A
  device test of that, mutation-checked, needed a second scenario before it
  meant anything: drawing after every update passes even a holder that never
  gives superseded frames back, since every frame then leaves through the
  draw side. Updates outpacing draws, which is a window drawing slowly, is the
  case that exposes it (four frames and a stall, against sixty).

  Subtitles on the Android player take the desktop's shape end to end:
  embedded tracks listed off Media3's tracks under the same numbering as the
  sound tracks, side-loaded files under negative ids, and Media3's cues drawn
  into the same `SubtitleOverlay` the desktop publishes, at the size the
  surface announces, so the surface composites them with no branch of its
  own. Text is laid out with the platform's text engine, white over a dark
  outline, at the cue's own size and place or the convention renderers share;
  bitmap cues are scaled into their rect. Three differences are stated rather
  than hidden. ASS styling goes no further than Media3's parser keeps
  (position, alignment, size): no per-run fonts, karaoke or vector drawing,
  which is libass's and stays the desktop's. A side-loaded file is attached
  by preparing the item again at the current position, so the sound pauses
  for as long as that takes. And closed captions are not offered: the
  desktop finds CEA-608 in the bitstream lazily, and Media3 surfaces it only
  for containers that declare it. Track languages come back in three letters,
  because Media3 normalises them to two and shared code should read one form;
  the platform gives the terminology code, so "ger" reads "deu".

  Six device tests cover it, each mutation run on its own once two of them
  turned out to share a test whose first assertion fell before the second
  could.

  Writing works on Android, and the `Transcoder` with it, unchanged: it was
  shared code written against the decoders and the writer, so it ran on the
  Android ones the first time. `MediaWriter` there is the platform's
  MediaCodec encoders and MediaMuxer, frames converted to YUV on the CPU in
  the matrix the desktop picks for the geometry and the file tagged with it;
  mp4, webm, ogg and 3gp through the muxer, .flac and .wav written here, and
  Matroska refused by name because the platform does not write it. The muxer
  takes every track before its first sample, so packets an encoder hands out
  before the last track exists are held and written once it starts.

  Codec family names (`h264`, `hevc`, `av1`, `vp9`, `vp8`, `aac`, `opus`,
  `flac`) are valid on both platforms now, so shared code can ask for a codec
  without knowing which platform picks the encoder. On the desktop a family
  tries the hardware encoder first and the bundle's software one after, which
  is only safe because a refused open leaves nothing behind; an encoder named
  outright still fails closed.

  Two of the first round's tests passed against the defects they were written
  for, and the reasons are worth keeping. A colour round trip proves the
  matrix only for a colour the matrices disagree on: the blue first used came
  back six levels off through the wrong one, inside the tolerance, where a
  saturated green comes back twenty-eight off. And the muxer's holding path
  never ran while sound and pictures alternated, since both tracks then exist
  before the first packet; only every picture before any sound reaches it.

  `skinema-demo-android` is the device harness, the desktop demo's
  counterpart. Watched on the phone: H.264 on the hardware decoder, a 1280x720
  AV1 file on the software one because that SoC has no AV1 block, and
  `hardwareActive` saying which, Fit and Cover, sound, seek and rate.

  Animated images play on Android too, by reading the containers rather than
  through native code. The platform animates GIF and WebP inside a drawable
  and hands out neither the frames nor their times, and does not animate APNG
  at all, but it decodes a single frame of each. So `ImageFrames` takes the
  three containers apart in Kotlin, wraps each frame's data as a standalone
  single-frame file (the pixels untouched, only the header rewritten to the
  frame's size), lets the platform decode that, and `ImageFrameSource`
  composes the frames by each format's disposal and blending rules. No pixel
  decoding was written, and that is what kept JNI out: the WebP and APNG gap
  listed above as a native candidate closed without one. Stills (JPEG, PNG,
  WebP, GIF, BMP, HEIF, AVIF) are the one-frame case of the same source, and
  `VideoDecoder` hands anything whose first bytes say image to it. The
  composition is held against ffmpeg's own composition of the tenth frame of
  each format, on files whose frames depend on the ones before them.

  The player plays them without ExoPlayer, which plays none of them as
  video. It paces the frames against a clock of its own and draws each
  composed picture into the same bridge, uploaded as a texture rather than
  through the input surface, with a timestamp it picks, so the mailbox, the
  hardware bitmaps and Compose see one kind of frame and `setSource` moves
  between images and video either way. ExoPlayer is built only when the
  first file that is not an image arrives. A still reads `Ended` unless it
  loops and its clock never runs, where the desktop's turns a 40 ms lap over
  and over. An image takes no side-loaded subtitle file, since ExoPlayer is
  what lays out cues. A composed picture comes off the GPU premultiplied, as
  Android draws every bitmap, so `acquireFrame` straightens it.

  The switch test found a defect older than the images: closing an
  `ImageReader` closes every image it handed out, so a change of size (any
  switch between files of different sizes) invalidated the frame in the
  mailbox and any frame a consumer held, and the next `acquireFrame` threw.
  A replaced reader is now kept until the last of its images comes back. The
  full suite then found a second one under load: a decoder being stopped can
  still release a frame, which landed in the reader already sized for the
  image as a stray frame of the wrong file. The bridge now holds decoder
  frames back while an image plays, ordered with the resize on its own
  thread.

  Thirteen player tests cover it, mutation-checked. Two first survivals
  sharpened the tests. A schedule that ignored the rate showed nearly every
  frame at 2x anyway, because each late wake caught up on the next, so the
  test now holds each frame to its time rather than counting frames. And
  drawing while hidden is guarded twice (the schedule wakes only at a lap's
  end while the frames are off, and the wake draws nothing), so only both
  mutated at once is caught, which is the answer wanted. One survives for a
  reason: drawing the decoder's last frame again into the image's new reader
  is overwritten in the one-slot mailbox within milliseconds, before any
  poll sees it, so the flag that prevents it guards a one-frame flash a
  surface could draw and no public call can observe.

  Chapters are read on Android too, by a parser here, since neither the
  platform extractor nor Media3 reads any. Matroska and WebM: the Chapters
  element among the segment's first children or, written after the
  clusters as a muxer adding chapters later does, through the seek head;
  the default edition, its top-level atoms, hidden and disabled ones left
  out. MP4 and QuickTime: the chapter track a video track names in its
  `tref`, which Apple's tools write, else the Nero `chpl` list, which mp4v2
  writes. ffmpeg writes both and libavformat lets the track win, so this
  does too. Ends a container leaves out are filled as libavformat fills
  them: the next start, and the duration for the last. Both decoders and
  the player report them, through a `MediaSource` as well; other containers
  have none on Android, and the contract says so.

  The fixtures are ffmpeg's own chaptered mp4, mov, mkv and webm, plus that
  mp4 twice more with one of its two chapter structures renamed out of the
  way, so each mp4 path is shown to be read on its own. The seek-head path,
  the edition choice and hidden atoms have no ffmpeg recipe that produces
  them, so a test builds that Matroska structure byte by byte, in a segment
  of unknown size. The first device run caught the element reader counting
  the id's length twice, which every Matroska file showed as no chapters.

  The player test for chapters found a defect in `setSource` on Android.
  The shape a switch keeps (a picture player takes files with a picture)
  was read when the call was made, and the player learns it has a picture
  only from ExoPlayer's track report, which arrives after the prepare. A
  switch asked for straight after construction therefore found a video
  player that thought it played sound alone, and refused the video file
  for carrying no sound. The open now asks the extractor whether the file
  has a picture, and the switch reads the shape on the player's thread,
  behind the open, as the desktop's queues behind its own.

  A review of the whole branch before the CI phase, six readers each on one
  part, found more than the phases had, and the two worst were about what
  leaves the phone and what a hostile file can do. The diagnostics and the
  bandwidth meter above are the first. The second: the QuickTime chapter
  track was laid out by expanding each stsc entry's samples per chunk as the
  file claimed, so a 400 KB file claiming 2^31 samples a chunk for a hundred
  thousand chunks held the open for 2e14 steps, on the player's thread. The
  walk is now bounded by the chunks and samples that exist. The image
  containers threw whatever a short read threw on a file cut short (where
  libavformat reads the frames before the cut, and now so does this) and
  believed any canvas size a header gave, so a cut GIF failed with an index
  exception from a call promised to throw `LibavException`, and a 65535 by
  65535 one asked for sixteen gigabytes.

  The consumer sink adapter had four. It opened a line and stopped it at
  once, so a renderer started before its format was known (an audio-only
  file at the open) played into a stopped line and stood. It counted all the
  sound since the last flush at the current speed, so a change of rate moved
  the clock by everything played so far (a minute at 1x read as two at 2x).
  It forwarded volume changes but never set the volume on a line it opened,
  which the `PcmSink` contract leaves to the player. And it ignored gaps in
  the timestamps, which the platform sink absorbs. The clock is now a list
  of stretches, each with the speed it was stretched at and any jump at its
  start, so a rate change or a gap reaches the clock at the frame it happens
  on. The audio decoder narrowed a 24-bit FLAC to 16 bits, against its own
  contract, because the platform decoder does unless asked for float.

  The player had more, mostly in what survives a change of engine or file.
  A video track kept off for a hidden picture stayed off for ExoPlayer after
  an image played in between, because the image engine cleared the flag
  without telling it. A switch while stopped for a hidden picture started the
  new file anyway. A sound player switched to a video took the video's shape
  and then refused sound files. A failed player rebuilt ExoPlayer on the next
  switch and played under a Failed state, and a close replaced the failure
  with Closed, where the desktop keeps it. REQUIRE with no hardware decoder,
  or a codec no decoder takes, played sound with no picture instead of
  failing, since ExoPlayer drops an unsupported track quietly. Quick steps
  aimed at the same frame, a side-loaded subtitle file dropped the chosen
  sound track (the re-prepared item renames every group, and the overrides
  then match none), and after a step the position read the seek's target,
  one frame short, instead of the frame shown. The open was posted from an
  `init` above properties the player thread reads, so it could run before
  they were set.

  The writer deleted a file that was already there when it refused before
  touching it (a .mkv, an unknown codec, a codec the device lacks), and a
  container that cannot hold a codec surfaced mid-write as an
  `IllegalStateException`. Refusals now come before the file is opened, a
  muxer refusal later is a `LibavException` that leaves no file, and a
  failed finish can be retried. On the desktop a family standing for one
  encoder was refused under the encoder's name rather than the family's.
  Smaller: ten-bit limited range was scaled with the eight-bit factors (white
  at 1020 of 1023), a stream with no declared duration reported its last
  frame's start as its end, a translucent picture copied out of a hardware
  frame came back premultiplied, a throw on the frame thread ended the
  process instead of failing the player, and a frame left queued while every
  image was out stayed there.

  Every fix has a test, and every test was mutation-checked. Three first
  passed against the fix they were written for. A loop whose sound is
  shorter than its picture showed no stall through the player, so the gap
  handling is held by feeding the adapter directly, and the same for a start
  before the format is known. And a failed player switched to a video was
  refused by the shape check before the failure could be what refused it
  (it had failed on a missing file, so it knew no picture), so the test now
  switches it to a sound file its shape takes. Left open: the first frame after a switch
  between sizes is drawn at the old size for one frame, since ExoPlayer
  releases it before it reports the new size, and HDR through the bridge.

  CI runs the Android target in a job of its own: both libraries compiled
  for it, the demo built, and both device suites on an x86_64 emulator at
  API 34 under KVM, one level rather than a matrix. The emulator has the
  software codecs alone, so the one assertion that expected a hardware
  decoder now asserts what the device has: AUTO on hardware where there is
  one, software where there is none. Skips are held to a ceiling as on the
  desktop rows. Two skip there: the image player's tests that hold every
  frame to its time, since the emulated GPU's first draws are slow enough
  that the newest picture replaces one a phone shows. The first emulator run
  also showed one of them racy everywhere: it drained the mailbox without
  waiting for the poster frame, so whether frame 0 counted as played
  depended on which came first, which is what made it fail now and then on
  the phone too. It takes the poster first now and times the rest from the
  resume.

  A later emulator run had a step back put up no frame at all, and the path
  it points at was wrong regardless of what set it off there. When the
  decode that finds the previous frame fails, the step fell back to an
  exact seek a millisecond before the frame shown, and an exact seek lands
  on the first frame at or after its target, which is the frame shown: the
  step stood still and said nothing. The fallback now aims a frame and a
  half back, by the track's rate, which lands on the previous frame at a
  steady rate. Half a frame back, the first fix tried, lands on the shown
  frame for the same reason, and the test that forces the discovery to fail
  catches both.

  What set it off on the emulator is the emulator's own. Its log shows the
  player's decoder unable to dequeue an output buffer for four seconds right
  after the discovery's decoder ran beside it, and the host ffmpeg behind
  both reporting slices with no parameter sets: the goldfish decoders lose
  state when two instances run at once. A phone runs the same pair every
  step without trouble. So the two step tests that discover on a second
  decoder skip on the emulator, the fallback test still runs there, and the
  job's skip ceiling is four (six once the second round added two more
  tests that step back the same way).

  The next run caught a real one, which a phone hides. A pause, and the
  freeze for a hidden picture, published Paused at once, while the clock
  stopped only when ExoPlayer reported it had stopped playing. Until then
  it ran on from the last frame's release time, a vsync ahead, and then
  jumped to ExoPlayer's position: on the emulator more than 50 ms after the
  state said Paused. The clock now stops at ExoPlayer's position in the same
  step as the pause. On a phone that window is a few milliseconds, too short
  for any assertion to see, so this fix is held by the emulator run and not
  by a mutation on the device: a tolerance tight enough to see it on the
  phone also sees the frame already on its way when the pause lands, which
  sets the position to itself and is correct.

  A second review of the fixes and the documents found the first round's
  work incomplete in places, and two of its own changes wrong. The manifest
  removal above was one: it reached past Media3. The check for an
  unsupported video track asked Media3's strict question, which also fails a
  stream merely past what its decoder declares, a file ExoPlayer plays. The
  step queue lost presses three ways: a frame already on its way when a
  press paused a playing player counted as the step's landing, a settle timer
  left by one step ended the next, and a seek that ran off the end never
  passed READY and stalled the queue for good. Steps now carry a token, land
  only on a frame published after their own seek, and settle on ENDED too.

  The hostile-input fixes did not go far enough. Titles of a chapter track
  had no total bound (a hundred thousand chapters sharing one 64 KiB title is
  6.5 billion characters), the stsc walk was bounded per entry but not
  across entries that do not increase, and every animated frame's file was
  built when the container was read, so a profile or palette every frame
  shares was copied once per frame. Titles stop at a megabyte, the walk
  never revisits a chunk, and frame files are built from ranges of the
  original bytes when they are decoded. The canvas cap moved to 2^27 pixels,
  enough for a 108 MP photo, and a canvas the device has no memory for is
  refused by name.

  The sink adapter had no way out of a write that never returns, which the
  `PcmSink` contract leaves to the player, and a reconfigure behind one
  threw a TimeoutException out of ExoPlayer's playback thread. A watchdog now
  closes the sink under a write blocked for three seconds, which fails the
  player by name. It also ignored the channel order Media3 asks for, so 5.1
  Vorbis and Opus from the platform decoders reached the sink in Vorbis
  order, counted a write that finished after a flush into the next
  generation, and let a format change play the old shape's tail into the new
  line.

  A switch checked the new file with the platform extractor, which reads a
  different set of containers than Media3, so it refused FLV the player
  plays and could pass a file the player then failed on. It now opens the
  file in a throwaway ExoPlayer with every track type off and asks whether a
  decoder takes the track the player's shape needs.

  The device run of those fixes then turned up one the first round had made
  itself. The platform's FLAC extractor does not hand out FLAC: it decodes
  the file and hands out PCM already narrowed to 16 bits, under audio/raw,
  and the raw decoder relabels whatever it is told rather than converting.
  So asking it for float, the first round's fix for a 24-bit FLAC, labelled
  16-bit samples as float and the decoder produced noise, while the test,
  which looked only at the label, passed. Raw tracks are no longer asked, a
  24-bit FLAC arrives through the decoder as 16-bit, which is what the
  platform gives, and the test now holds the samples to the tone they are.
  The player is not affected: Media3 reads FLAC itself.

  Two of the round's guards are not visible on the phone, and are kept as
  defence rather than proven: the step that lands only on a frame published
  after its own seek, and the wait for frames still on their way when a
  press pauses a playing player. Mutated singly or together, nothing fails,
  because this phone's ExoPlayer releases no frame after the pause. The
  same holds for a seek that ends at ENDED without READY, which this
  phone's player does not do on the fixtures. And on the emulator the clock
  of a paused player was set back to the last frame released after the
  pause, which lags the clock there by two frames: frames released while
  the clock stands now move it only for a seek's landing.

  A later emulator run showed the pause fix incomplete for a hidden
  picture. While frames are off, the clock follows ExoPlayer's position on
  every tick, and it kept doing so while stopped. That position, read on
  the application thread, is the last one ExoPlayer's playback thread
  published, so the pause read a value from before the stop, and the
  playback thread then published where its own clock had actually stopped:
  on the emulator 51 ms later, which the next tick copied into a clock the
  state already called Paused. The tick now follows ExoPlayer only while it
  plays, or once to stop a clock still running. As with the pause fix, the
  window on a phone is a few milliseconds, so the emulator run is what holds
  it.

  The documents close the phase. The README names Android in its opening,
  gives the Android dependency and the `-jvm` coordinates a non-Gradle build
  now needs, and its modules table states both floors.
  `docs/guide/android.md` is the consumer's page for the platform: the
  engine, what leaves the phone (nothing, and which Media3 defaults it took to
  say so), hardware frames, and every member whose answer differs, each with
  its reason. The other guides say where they describe the desktop alone and
  point there, and the architecture page describes the two engines behind
  one API.

- **M24: streams through the player (decided 2026-11-01).** `MediaSource`
  (M15) reached the two decoders and nothing else: the player, its
  `setSource` and the transcoder took a `Path`, so no stream could be played.
  M15 stopped there because the desktop player runs separate demuxers (the
  picture on the decode thread, the sound in its pipeline, subtitles in
  theirs), and one forward-only byte stream cannot feed three. That decision
  was left to a streaming consumer, and none has asked. It is taken now
  anyway: what a consumer needs is not this library's to decide, so the
  player plays streams, live ones included, before 0.9.0 ships.

  **One input type at the edge.** `MediaInput` is `File(path)` or
  `Stream(source)`, and the player's constructor, `source`, `setSource` and
  `Transcoder.open` take it in place of a `Path`. That breaks every call
  site, which a minor release allows and which one honest type is worth: an
  overload pair would have left `source` unable to say what is playing.

  **Two shapes of stream, two answers.** A stream that can seek is read the
  way a file is: each side opens its own demuxer, through a cursor of its
  own over the one source, and the cursors take turns. Track switches,
  subtitles turned on mid-play and a step back then behave exactly as on a
  file. A stream that reads forward only gets one shared demuxer whose
  thread routes packets to the picture, the selected sound and the selected
  subtitles. One demuxer for every stream was the other option and was
  turned down: on a seekable stream it makes every track switch and
  subtitle selection re-seek the picture. What a forward-only stream cannot
  do, the player says through `seekable` (seeks and the step back do
  nothing, a loop ends at the end of the stream) rather than pretending.

  On Android the player already has one demuxer, Media3's, which reads
  through a `DataSource`. The stream reaches it through an adapter, and a
  forward-only one through a tape that keeps the head of the stream, so
  Media3's format sniffing and the switch's probe can read it again. The
  decoders there read a forward-only stream through Media3's
  `MediaExtractorCompat`, which ships in `media3-inspector` (Apache-2.0,
  40 KB, nothing reported anywhere), where the platform extractor needs
  random access.

  A stream is asked once, at the open, whether it can seek: a source at its
  start that answers a seek to zero with zero can. The player owns what it
  is handed. A switch releases the stream it leaves, which closes it once
  the last side still winding down on it has let go, and a close closes it
  at once, without the lock, because closing is how a read blocked inside a
  stalled stream is broken out of.

  The shared demuxer reads ahead the way ffplay does: about a second of
  each stream it routes, past which it waits, unless a side is waiting on
  an empty lane, since a full sound lane and a starving picture would
  otherwise wait on each other for good. The lanes made ready at the open
  count before a side takes them. The first version left them out and a
  fast source was read to its end in the moment between the open and the
  first claim, which the rejoin then showed as a jump to the stream's last
  keyframe. While the picture is hidden and time runs on, its lane keeps
  only what follows the latest keyframe, and the rejoin starts there. Under
  a pause it is not trimmed, since the sound stops too and both pick up
  where they stood. A track switch or a subtitle selection takes effect
  from the next packets, and the clock steps to where they are.

  Every behaviour was mutation-checked, and five first passed against the
  defect. A step back on a live stream decoded forward looking for an
  earlier frame, read the stream to its end and ended the player, while the
  frame and the position the test looked at stayed put. It now checks the
  state too. A settle that did nothing passed a test asserting a refusal
  that came for another reason. The rule that a starving side keeps the
  reading going matters only at the byte cap, which no fixture reached, so
  that cap is a test parameter now. Three are kept as guards no test can
  see. Turning the lap is gated, but a lap on a live stream reads nothing
  and the existing rule for an empty lap ends it anyway, at the same
  position. Parking the hidden picture's lane bounds memory, not behaviour.
  And the rejoin's resync to the newest keyframe is defensive, since a
  parked lane already starts at one.

  Android has no shared demuxer, so a live stream there feeds one decoder:
  the player through Media3, or the picture of a transcode. A transcode
  asked for its sound too is refused by name, since two readers over one
  tape part ways as soon as one runs past what it keeps.

  A review of the branch by four readers, each on one part, found the
  close broken where it mattered most. The stream was closed only on the
  decode thread's way out, and that thread is exactly the one a stalled
  stream holds: waiting on an empty lane, or inside the source's read. So a
  close returned after its budget with every thread still parked and the
  consumer's source open. The test that named it closed while the lanes
  still held a second of read-ahead, so the threads never stood on the
  stall. The close now breaks every read from the caller's own thread
  first, waiting for nothing, and the test waits for the picture to stand.

  Ownership had gaps: a source whose `seek(0)` threw, a switch replaced by
  a later one before it was made, one still waiting at the close, and a
  `setSource` after the close each left a stream nobody would close.
  A switch released the stream it left, which waits for its last reader,
  and a reader stuck inside it kept it open for good. Such streams are
  kept now and closed at the teardown. The shared demuxer handed out lanes
  after its close from parameters it had freed, refused a second lane on a
  stream (a subtitle track turned off and on again inside the old reader's
  wind-down killed the new one), and a stream that ended before the others
  left its side starving for good, which turned the read-ahead bound off
  for the rest of the input. That last is judged in stream time now, since
  a fast source reads seconds of stream before any wall-clock wait could
  run out.

  On a live stream, every re-anchor of the sound flushed what the line held
  and cropped from the lane's next packet, which is after it, so a resume, a
  step and a rate change each dropped sound and stepped the clock on, and
  device recovery played the whole outage back behind the picture. The
  re-anchors that cannot be honest there are not made, recovery crops the
  backlog to the clock, and a rate change lets the line play out. A picture
  rejoining a lane with no keyframe queued is no longer flushed, and the
  hard cap no longer drops a picture lane's only keyframe.

  On Android, Media3 answers any seek on an unseekable stream by reloading
  it from byte zero, which the tape serves for its first 8 MiB and then
  refuses: a step forward, a resume from the end, a side-loaded subtitle
  file and a hidden picture coming back all did that. None of them is made
  on such a stream now, and its hidden picture keeps decoding instead of
  giving up a track it could not get back. Ordinary Matroska and WebM did
  not open at all read forward only, since Media3 seeks to the Cues a muxer
  leaves at the end, and are read without them now.

  Four fixes have no test that can tell them apart from the defect: the
  live re-anchors, the recovery crop and the rate change change what is
  heard by a buffer's worth, and the keyframe rules change what a codec
  shows rather than anything the player reports. They are kept as reasoned
  fixes and recorded as such.

- **M25: the jar tells a native image what it does (2026-12-17).** A GraalVM
  native image resolves only the foreign calls and reflective lookups
  registered at build time, so every one of them has to be declared or the
  call fails in a consumer's binary and nowhere else. `skinema-core`'s jar
  carries that declaration under
  `META-INF/native-image/dev.hivens/skinema-core/`, which `native-image`
  reads without a consumer configuring anything: 43 downcall shapes across
  libav and libass, the four callbacks those libraries make back into this
  library (get_format, the two avio ones, libass's silencer), the three of
  those whose method is found through a `MethodHandles.Lookup` and therefore
  has to survive as reflection, and the JDK entries JavaSoundSink reaches in
  java.desktop. It also unlocks `SharedArenaSupport`, which M24's shared
  demuxer needs: it keeps its native state in a shared arena and CLOSES it,
  which an image refuses without that option.

  **The file is generated, not written.** Written by hand it goes stale at
  the next binding added, silently, and the failure lands in a consumer's
  build rather than in this suite. So each binding object records its
  descriptor at the one place it reaches the linker (`Foreign.downcall` in
  `Libav.fn` and `Ass.Bindings.fn`), each callback is declared as an `Upcall`
  next to the code that installs it, and `NativeImageMetadataTest` renders
  the file from both and compares it against the committed copy
  (`SKINEMA_WRITE_NATIVE_METADATA=1` rewrites it). The same test holds the
  sources to those seams: a `downcallHandle` outside those two files, or an
  `upcallStub` outside `Foreign.kt`, fails the suite, and the declaration
  count is held against the registry so a callback in a class the test does
  not initialise cannot drop out. `chooseHwFormatUpcall` is a top-level value
  for the reason `loadFailureMessage` is one: touching `Libav` loads the
  libraries, and what a native image has to be told must be readable on a
  machine that has none.

  **The natives bundle is deliberately NOT registered as a resource.** A
  binary carrying its own FFmpeg duplicates tens of megabytes on a machine
  that has the libraries anyway, which is the common case for the platform
  this is most used on. So in an image the classpath probe finds nothing,
  `NativeBundle` returns null and the loader goes to the system set or to
  `skinema.libav.dir`. A consumer who wants it inside the image registers the
  glob in their own metadata, which the README says.

  **Verified in a real image rather than by inspection**, which is the whole
  point of the check: `:skinema-core:nativeCheck` builds a check program
  against the jar and RUNS it, on Linux, macOS and Windows in CI: a file with
  hardware decode, a seekable stream through the avio upcalls, a forward-only
  stream through the shared demuxer, a rendered subtitle frame and an audio
  line. Only the JDK half of the metadata cannot be generated, and
  `:skinema-core:nativeAgentRun` records it; a macOS run recorded the same
  four entries as Linux, so the file is not one platform's.

  Two findings worth keeping. The JDK's audio code loads `libjsound` through
  `java.home`, which an image does not set, so the built-in sink needs
  `-Djava.home=<the directory holding it>`; and on macOS `native-image`
  copies no audio library into the image at all (Linux gets `libjsound.so`,
  Windows `jsound.dll`, macOS neither), so there the sink cannot open however
  the image is run and a consumer brings their own. The second was found by
  reading the two runs against each other rather than by the check failing:
  an image with no audio backend and a machine with no device answer with the
  same `IllegalArgumentException` naming no matching line, because with no
  mixer there is nothing to refuse specifically. The first version of the
  check read that exception as "no device here" and passed on macOS while the
  sink was dead there. So the caller says instead
  (`SKINEMA_CHECK_REQUIRE_AUDIO=1` means a line the JVM can open exists
  here), and no CI row sets it, because the two runners with no device cannot
  carry it and the one with a device is the one whose image cannot use it. A
  developer machine with a device is where it is held, which is where the
  Linux side was proven.

- **M26: the file after this one (2026-12-24).** `setNextSource` hands over the
  file that plays when the current one ends. The reason is the pause between two
  songs. A queue that waits for `Ended` and answers with `setSource` cannot have
  none: the end has to be noticed, the file opened and the sound started, and
  the samples in between do not exist. Two commits before it had taken the
  avoidable part out of that pause (the end was found by a poll of 100 ms, the
  device was reopened for a file of the same shape, measured at 16 ms), and what
  was left is the part only a file known in advance removes.

  **The join is one line carrying two files**, not two lines faded or butted
  together: the pump swaps decoders at the end of the stream and the device never
  learns that anything happened. That puts the difficulty where hearing lags
  writing, and the rule there is that the player speaks for what is heard. See
  "Two files on one line" in docs/internal/threading-and-clocks.md. Held by tests
  that compare every byte the sink was given with the two files decoded on their
  own, so a sample lost, doubled or invented at the seam fails by content.

  **Encoder padding needed nothing.** An mp3 or an aac codes whole blocks and
  notes how much at either end is not the song. FFmpeg's demuxers and decoder
  already drop it: two one-second mp3 files come out as exactly 88200 frames.

  **With a picture the files meet at the last frame's end**, on the lap wait a
  loop uses, because sound and picture of one file rarely end together and
  joining the sound alone would pull them apart for the length of the next file.

  Decided against: crossfading, which is an effect and a consumer's to want, and
  a queue inside the player. One file ahead is all a seam needs, and the order,
  the shuffle and what "next" means stay the consumer's.

- **M27 (a frame can stay in its planes, 2026-12-25).** A 4K frame cost most of its time after the decode: swscale to
  RGBA, 33 MB copied into a Skia raster, 33 MB uploaded. An eight-bit 4:2:0
  picture is 12 MB as decoded, and a shader makes the colour while drawing.
  `VideoPlayer.acquireFramePlanes` hands it out that way, `VideoPlanesImage`
  draws it, and the desktop surface does both. Numbers and what it costs are in
  section 13, under the interop entry this grew out of.

  **A second output, not a replacement.** `acquireFrame` still promises RGBA,
  because that is what a consumer with a texture and no shader needs, and it is
  what everything that is not eight-bit 4:2:0 arrives as anyway. The last call
  made decides what the decode thread makes next, so nothing is made twice, and
  each slot carries a tag that says what its bytes are. The tag travels with
  the array through the queue and the mailbox, since sizes alone can coincide.
  The desktop surface took planes by default at first. Since 2026-12-26 they are
  a parameter, `planes`, of `VideoSurface` and `VideoFrameHolder`, and off:
  nobody has seen them in a window on Windows or macOS, and the failure to fear
  there cannot be seen from the JVM. A driver that will not build the shader has
  Skia log a line and draw nothing (Skiko passes on no such error, and what it
  hands a component is the canvas of a recording, with no GPU behind it to try
  the shader on). So a consumer offers the switch and a person throws it. What
  does raise is caught: `planesFailure` keeps it and the holder goes on from
  RGBA, taking the picture a failed draw left out from the player again, through
  `offerAgain`. `drawnFrom` counts a frame when the draw after it begins, since
  the recording comes before the drawing.

  **The buffers are reused, and that changes what a borrow means.** Memory
  taken fresh for each frame cost more than the copy into it. So a frame's
  planes live in one of three sets written in turn, a set being free once
  neither the current frame nor the drawing thread's last one uses it. What
  protects a recorded picture on the renderers that replay it on another thread
  is that the surface lets the window draw one frame before it takes the next.

  **Three planes, because Skiko's enum lags Skia's.** The two-channel type
  exists under another name, and resting on that would break the day it is
  corrected.

  Reviewed by three readers, one of which only ran things. The reading found
  that the two conversions disagreed on a range the format implies, that a
  handover between the two kinds could draw nothing for a refresh, and that a
  frame kept too long was a crash where the documentation promised a stale
  picture. The running found that a wide-gamut surface got the colour
  unconverted and that a copied frame was not the one drawn, and then, below
  all of this, the two device defects M11 records.

  The fixes for those were read again by someone else, since a fix is code
  nobody has reviewed. The copy made through the shader took the frame under
  the lock and drew it outside, so closing the holder meanwhile ended the
  process, five runs of five. A frame's Skia objects belong to its last user
  now, a draw as much as a copy. And the frame was drawn by scaling the canvas,
  which rounded the rectangle's edges on the way down and up again and lost a
  row of pixels where one lay on a half. The shader is scaled instead. The
  colours held: every matrix and range against arithmetic of the tester's own
  came out within a level, on the CPU and on the GPU, and so did every siting
  at the picture's own size.

- **M28 (times that start over, 2026-12-27).** A transport stream joined end to
  end played its first part and raced through the rest. Found by the consumer with
  a file made for another check, and as old as the player: a picture is late when
  its time is behind the clock, and past the seam all of them were.

  **On the packets, not in the player.** The picture, the sound and the subtitles
  have a demuxer each, and the player only ever sees what comes out of them, so a
  correction there would have to be made three times and agree. `PacketTimes`
  makes it as a packet is read. FFmpeg's command line tool does it at the same
  place.

  **What was measured before it was built.** The fall was there at every seam
  (-960 ms for parts of a second). A clock that went from three hours to zero did
  not fall at all but leapt ahead by 23.5 hours, since FFmpeg reads it as 33 bits
  run out, and there the picture would have stood still and not raced. So a leap is
  a seam as well.

  **What it leans on.** `AVPacket.pos` is the byte a packet starts at in both
  demuxers it watches, and every reader sees the same packets in the same order,
  since nothing here discards a stream. A reader that would set `AVStream.discard`
  breaks the second.

  **The rule was written twice.** The first one took the bounds of FFmpeg's tool
  (a fall of 100 ms, a lead of ten seconds over the other streams) and passed every
  test it was given. A second reader put ordinary files through it, and it broke
  them: a sound that ends early, a slide every fifteen seconds, a DVD with pictures
  put in order, two programs in one stream. A tool that is told to convert a file
  may guess, and a player that showed the file right yesterday may not. What came of
  it is a rule that asks for proof, and a check worth repeating for any change below
  the decoders: a hundred files with one clock, every picture, every chunk of sound
  and forty seeks in each, held against the release before. All the same.

  The same reader went over the second rule and found it too shy: no seam with AC-3
  sound at all, whose last frame comes without a byte, and most broadcasts have it. A
  clock restarted in the middle of a recording changes each stream at a byte of its
  own, which one boundary for all could not say.

  How it works is in docs/internal/decoding.md. Not looked at: chained
  Ogg, and Android, where Media3 has the demuxer.

Adoption bar (the primary consumer): the launcher takes skinema as a
normal published dependency once 0.x is on Maven Central with bundled
natives for its official platforms, the background harness has survived
a long soak without RSS growth, and the API has gone a full milestone
without breaking changes.

All three clauses are now answered. The first two by the consumer itself
(section 13, the Coil question): it takes compose/skiko/natives from Central
as ordinary dependencies, on the `decode` tier.

The soak clause is measured, 2026-08-28: two hours of looping 1080p30 through
the published full-tier bundle with GPU decode, 214692 frames at 29.8 fps,
`hardwareActive` true throughout. What it took to answer honestly is worth
recording, because two shorter runs answered it wrongly first. An instantaneous
RSS is a sawtooth whose teeth depend on where the collector happened to be, so
the tool reports the LOW-WATER MARK, and even that needs a long enough run:
warm-up here lasts twenty-five minutes, which is why a thirty-minute run's
windows all contain climb and reported drift that was not there.

Over two hours the floor climbs to 334 and holds nine samples, to 366 and
holds, then to 391 where it sits for THIRTY consecutive samples, half an
hour flat. It reaches 408, and then falls: 402, 397, 397, 397, 348, 291. A
hundred and seventeen megabytes handed back to the operating system, after
which it climbs gently again.

That drop is the evidence, and it is stronger than a flat line would have
been: a leak cannot return memory. What the series shows is a runtime taking
and releasing, not a pipeline accumulating.

The frame rate in that line says the run kept up on the machine it ran on. It
is not a benchmark and must not be quoted as one: the same machine has since
been found to degrade over its own uptime for reasons outside this project, so
a throughput number from it means "did not fall behind" and nothing more. The
FLOOR is the measurement, and a floor is what it is whether the run is fast or
slow, which is why that is the quantity the tool reports.

### What that run did NOT cover, and the gate that follows

`SoakMain`'s only consumer-side call was `acquireFrame`, so the run exercised
decode, pacing and the mailbox and stopped there. It never built a Skia image.
That left `VideoFrameImage`, the one component whose whole job is holding
native memory, and the memory a heap profiler cannot account for, outside
the run that exists to prove native memory does not grow. The run also predates
the rewrite of that class and of its overlay sibling.

So the soak now carries `-PsoakImages=true`, which puts frames through a real
`VideoFrameImage` in the shape a consumer uses it: the loop rasters, because it
holds the frames, and a second thread draws, reclaiming and reading at a
screen's cadence. That is the Compose surface's split with the roles named the
other way round, and it is what puts the borrow across a thread boundary rather
than leaving it a single-threaded exercise.

**This is a pre-release gate, not a pre-merge one.** The unit tests and their
mutation checks answer what closes and when; they run for milliseconds over
four-by-four images and cannot answer whether a native allocator accumulates
over hours of eight-megabyte rasters. Only a long run does, and only the floor
in it. Two runs are owed before a release: images with sound off, comparable
with the series above, and images with sound on, which is the consumer's own
shape and the only thing that exercises the audio thread, its watchdog and a
device handle held for hours.

Run it with `-Phardware=OFF`. The question is whether the image holder
accumulates, and that does not depend on where the frame came from, while GPU
decode puts the frame download on the same memory bus the compositor uses,
which makes the run intrusive on a desktop for no gain in what it measures.

### Both runs are in, and the answer came from a profiler rather than a third run

Sound off, two hours, images through a real `VideoFrameImage`: the floor by
third reads 58 (warm-up), 195, 184, a settled drift of **-11 MB**. The floor
came back down, which a leak cannot do. `pending` was 0 at teardown after
445k draws from the second thread, so the borrow rule of M19 holds across a
thread boundary at that scale.

Sound on, at zero gain, two hours: 61 (warm-up), 191, 231, a drift of
**+40 MB**. That number is not usable as it stands, because the machine
suspended for eleven hours inside the run, and pages that leave for swap and
come back move a floor without anything having accumulated.

Chasing that +40 is where the round was spent, and the method notes matter
more than the number.

**async-profiler in `nativemem` mode reports allocation VOLUME, not
retention**, and `--live` does not change that for native memory (measured:
279854 against 280119 for the same window with and without it). Two windows of
equal length therefore compare allocation rates and say nothing about what is
held, which is what an earlier reading of them wrongly claimed. Scaling the
window length is what exposed it: a two minute and a ten minute window came out
at exactly 5.00 to one, in three unrelated subsystems at once, which is the
fingerprint of a rate times a duration.

**heaptrack answered it in one run, and the control is the whole argument.**
Leaked at exit, meaning never freed by the process: 37.90 MB over ten minutes,
38.07 MB over one. Ten times the runtime, the same total, while the call count
doubled. A JVM that only sleeps for a minute and does nothing else leaks 23.74
MB of the same shape, all of it `os::malloc` inside libjvm. So roughly 24 MB of
that figure exists before a line of this code runs, the remainder is a constant
addition from threads, their GC structures and JIT arenas, and none of it grows
with time. What heaptrack calls a leak is everything unfreed at exit, and a JVM
frees none of its own structures there by design.

**Nothing from libavcodec, libavformat, libavutil, libswresample, libskiko or
libass appears in the leaked set at all.** The soak closes the player before
exit, so pipelines are torn down and codec contexts closed, and what survives
that is genuinely held. Nothing of ours does.

The staircase shape of the floor is the allocator. glibc takes an arena per
thread and returns freed memory to it rather than to the system, and capping it
with `MALLOC_ARENA_MAX=2` cut a two minute climb from +28 MB to +10 MB with
everything else identical. Inside libav the retained blocks come through
`av_buffer_pool_get`, which is a pool by construction: a block returns to the
pool on unref instead of being freed, and the pool grows to the high water mark
of concurrent buffers and then stops. That is the shape, plateau and step, and
not a ramp.

**Why there is no third run.** Two identical 21 minute runs of the same
configuration gave settled drifts of +3 MB and +31 MB. The spread between runs
on this machine is the size of the signal, so no single run of any length
decides a question of this magnitude, and the profiler evidence is what closes
it instead. The machine's own instability is the reason, and it is recorded
outside this file.

### The same two runs for planes

M27 put another holder of native memory on the screen, `VideoPlanesImage`, which
writes three sets of buffers in turn where `VideoFrameImage` makes an image per
frame, so what the runs above say of the one does not carry over. Both were run
again on 2026-12-25, two hours each and side by side, 1080p30 decoded on the CPU,
the heap capped at 256 MB, every frame in planes (214084 and 213367 of them),
`pending` never above one.

The verdict line said +33 MB with the sound off and +40 with it on, and both were
wrong. After an hour the system had swapped 120 to 170 MB of each process out, so
the resident set fell and climbed back, and the middle third's floor was the
bottom of that fall. Resident and swapped together make a staircase: 384 MB from
minute 25, 427 from minute 54, 431 at the end with the sound off, and 439, 476
and 483 with it on.

The steps are the Java heap. It is collected about once in half an hour here, each
stretch without a collection ran a little longer than the one before, and a page
the heap has grown onto stays. Taking off the largest heap reached so far, what is
left keeps between 258 and 272 MB from minute 30 to the end with the sound off, and
between 308 and 324 with it on, and a line fitted through either does not rise
(-0.5 and -3.3 MB an hour). So nothing accumulates, and `SoakMain` counts this way
now: swap included, the largest heap taken off.

## 12. Version pins (2026-12)

| Component | Version         | Note                                   |
|-----------|-----------------|----------------------------------------|
| JDK floor | 22              | java.lang.foreign final                |
| Toolchain | 25 (LTS)        | foojay resolver fetches if absent      |
| Kotlin    | 2.5.0           | matches the primary consumer           |
| Compose   | 1.13.0          | matches the primary consumer           |
| Skiko     | 0.156.1         | what Compose 1.13.0 ships; compileOnly |
| AGP       | 9.5.3           | the Android target (M23)               |
| Gradle    | 9.9.4 (wrapper) | hash pinned, read from Gradle's own    |
| FFmpeg    | n9.1.x          | sonames in section 4                   |

Read off `gradle/libs.versions.toml` and the wrapper properties rather than
remembered: the table had stood at Kotlin 2.4.10, Compose 1.12.0, Skiko
0.150.1 and Gradle 9.7.1 while the build had moved past all four, which is
M19's lesson about a document that asserts nothing. The paragraph below still
holds for the pair it is about, with 1.13 as the floor it names.

Compose and Skiko are ONE pin in two lines, and a bot that reads the catalog
cannot know it. Skiko is `compileOnly` here on purpose (section 10's
single-sourcing), so the copy that runs is the one the consumer's Compose
brings; the catalog's number decides only what this repo compiles and tests
against. Move Compose alone and the two disagree, in this repo first, where
`skinema-compose`'s tests resolve the Skia API transitively from Compose while
naming the native runtime by the catalog's version, which is how one version's
classes end up over another's natives. Because Skiko is the consumer's copy,
compiling against 0.156.1 makes Compose 1.13 a FLOOR rather than a preference,
and a release that moves it says so in its notes, as 0.10.0 did.

## 13. Open questions

- ~~Core API shape~~ resolved in M1: poll-based, no coroutines in core;
  skinema-compose owns the adaptation.
- ~~dav1d in trimmed builds: build it ourselves or take BtbN's?~~ settled
  by M3 and everything after it: every source dependency is built here,
  static, from a pinned tarball with a recorded sha256, dav1d and libvpx
  included. BtbN builds no macOS at all, which decided it, and taking a
  third party's binary would put a component in the bundle whose contents
  no check in this repo can state.
- ~~Windows/macOS arena + library unloading behavior on session close~~
  answered by construction, not by a platform test: every `libraryLookup`
  takes `Arena.global()`, so the libraries load once and stay for the life of
  the process. There is no unload path whose semantics could differ per OS.
  That is the choice rather than an oversight: a decode thread outlives any
  single player, and an upcall stub freed while FFmpeg still holds the
  pointer is a crash rather than an error.

  Edited 2026-12-17: this said "and both upcall stubs" take the global arena,
  which was true of the two that existed when it was written (libass's
  silencer and get_format, both process-lived) and has not been true since
  M15. The two avio callbacks are bound per source and live in the arena of
  the session that made them (a confined one for a decoder, M24's SHARED one
  for a stream's demuxer), because a stub must die with the source it reads
  rather than outlive it for the process. The stated reasoning is unaffected,
  since those stubs are freed exactly when FFmpeg has stopped holding them.
  What it does affect is a native image, which supports closing a shared
  arena only under `SharedArenaSupport`: see M25. What IS per-OS is LOADING, and each half of it has its own gate:
  the Windows preload list and import closure (tools/check-windows-bundle.sh),
  the `$ORIGIN` and `@loader_path` rewrites the bundle build asserts, and
  the host-dependency surface declared in tools/bundle-surface.txt.
- ~~The intermittent post-seek freeze~~ root-caused and fixed 2026-06-11
  (the awaitClockWrap park hole, M5 section). The extrapolation
  question is decided against (M5 section); the ~one-buffer post-seek
  hold stays by choice. ~~A read-ahead frame queue~~ shipped in M6
  (`readAheadFrames` and the pacer-thread architecture; reasoning in
  the M6 milestone entry). The catch-up residue is resolved
  (2026-06-11): runs ride the convert=false drop-run behind a pure
  publish policy, where frames later than 250 ms drop unconverted, a
  starvation guard surfaces one per 150 ms, so a chase costs bare
  decode and an overloaded machine degrades to a slideshow instead of
  a freeze. Refined 2026-12-24: the 250 ms rule answers a clock jump and
  not a machine that decodes in time and cannot make every picture, which
  sat at the threshold showing six frames a second with most conversions
  thrown away. The fill side now leaves out a frame that would land after
  its successor is due (`landsInTime`), and the slideshow is what is left
  for a machine that cannot even decode in time.
- ~~Whether Nexira's existing background "animated" path (Coil) migrates to
  skinema or stays separate until skinema proves itself~~ settled by the
  consumer rather than by this file, and settled the way it hoped: the two
  libraries split by whether the picture moves. Coil keeps static images --
  it fetches over the network and decodes through Skia, which is what it is
  good at, and everything that moves goes through skinema, which is stated
  in the consumer's own build file. What forced the split is not a
  preference: `coil-gif` is Android-only and does not resolve on desktop at
  all, so there was no animated path in Coil to keep.

  It is a normal published dependency, not a source include: `skinema-compose`
  and `skinema-skiko` at 0.7.0, `skinema-natives` at 8.1.1-1, and the `decode`
  tier, the same one M18 taught to write. Only the HOST classifier ships,
  because bundling all of them put ~35 MB of other platforms' libraries into
  every package. Eleven files use it, audio among them.

  That closes the first two clauses of the adoption bar below: on Central with
  bundled natives for its platforms, and adopted as an artifact. The third --
  a milestone without breaking changes, is the one still running.
- GPU zero-copy interop: **waits on a Vulkan backend rather than on demand**,
  which is a change from "revisit when a consumer needs it". Hardware DECODE
  shipped in M11; what is left is the round trip, since every hardware frame is
  downloaded with `av_hwframe_transfer_data` and swscaled to RGBA, leaving the
  GPU only to come back as a texture.

  Checked against the pinned Skiko rather than assumed, and re-checked the same
  way when the pin moved to 0.150.1: `BackendTexture` exposes `makeGL` and
  nothing else (no Metal, no D3D, no Vulkan variant), and `Image` exposes
  `adoptTextureFrom` with no YUV or YUVA factory at all. `GraphicsApi` lists
  `VULKAN` and the jar carries zero Vulkan implementation: a constant with no
  executor. `DirectContext` does expose `resetGL`/`resetGLAll`, so handing GL
  state back to Skia is at least possible. Six Skia bumps (m144 to m150) moved
  none of it.

  Read again on 0.156.1 (2026-12-24), which Compose 1.13.0 brings, and part of
  the above no longer holds. `DirectContext.makeVulkan` and
  `BackendRenderTarget.makeVulkan` are there, with a `VulkanMemoryAllocator`.
  `BackendTexture` still has `makeGL` alone, `Image` still has no YUV factory,
  and nothing in the jar draws a window through Vulkan: `SkikoProperties` reads
  no such render API and on Linux the window is GLX. Upstream has since added
  `BackendTexture.makeVulkan` in the graphite module (`skiko-graphite`, on
  Central beside `skiko-ganesh`). So Skia can be given a Vulkan context of
  one's own, and a Compose window still cannot be handed a Vulkan texture.

  Where it does move next is worth naming, since this entry gates on it: Skiko
  0.151.0 adds a graphite module, Skia's second-generation backend. Compose
  1.12.0 ships 0.150.1, so it is not here yet, but the version that brings it
  is the one to re-read this section against, rather than waiting for a Vulkan
  entry to appear under the name this entry predicted.

  Two blockers follow, and the second is the expensive one. **One door, three
  bridges**: `makeGL` needs a GL context, which exists on all three platforms
  but is the default only on Linux, and the import into it is per-platform
  regardless: DMA-BUF through EGL, `WGL_NV_DX_interop2`, IOSurface through
  `CGLTexImageIOSurface2D`. **Skia cannot take NV12**: with no YUV texture
  entry, the two planes become two GL textures and the conversion is a shader
  WE write, running on Skia's own context, where GL state and Skia's cache
  corrupt each other quietly.

  Vulkan removes both: `VK_KHR_external_memory_fd`/`_win32` make the import one
  API instead of three vendor bridges, and `VK_KHR_sampler_ycbcr_conversion`
  samples NV12 natively, so the dangerous shader belongs to the driver. Doing
  the OpenGL version now means writing the riskiest part by hand, three times,
  to arrive at an API where neither piece is needed.

  Two costs that are not code and do not change with the backend: it cannot be
  verified in CI, because no runner has a GPU (the subject of its own issue),
  so it would be provable only on a maintainer's machine; and it is a second
  parallel output from a module that deliberately has no UI dependency, since
  `skinema-core` emits RGBA bytes and a texture handle is not bytes.

  The measurement that would settle whether it is worth doing at all was taken
  on 2026-12-24, on an Intel Iris Xe over VAAPI, a 4K60 H.264 file, one thread:
  the download with its wait for the device 16 to 20 ms a frame, the swscale
  pass 36 ms from NV12 (9.5 since it goes through planar 4:2:0, see
  docs/internal/decoding.md) and 7.5 ms from a software decoder's planar frame,
  and the copy into the consumer's array a few more. Against a 16.7 ms budget
  the round trip does not fit at 4K60 on that machine whichever way it is
  converted, and at 1080p it is a quarter of all that. So what interop would
  buy there is the download, and the conversion can be had without it.

  That second half needs no texture handed across: Skia takes the planes as
  they are (`ColorType.GRAY_8` and `R8G8_UNORM` are in the pinned jar) and a
  `RuntimeEffect` shader does the matrix on the GPU, on every backend alike.
  It moves the conversion off the CPU for software decode too, where it is the
  larger part of what a 4K frame costs after the decode. Not built yet, and the
  frame contract is RGBA bytes, so it is a second output beside that one. Next
  in line as a prototype. The interop issue stays open for the download.

  Built on 2026-12-25 (M27), and one line above turned out wrong. The pinned jar carries `R8G8_UNORM` by name and
  refuses it: Skiko's colour type names past `RGBA_F16` do not mean what the
  native side takes them for (the demo's `PlaneTypesMain` prints what each
  becomes inside a shader), so the name that does behave as two bytes a pixel
  is another one, and a path resting on that would break the day the names are
  put right. So it is three planes, not two. An eight-bit 4:2:0 picture leaves
  the decoder as it lies, NV12 repacked to planar by swscale on the way. Each
  plane goes to Skia as an `ALPHA_8` image, and the shader does the matrix,
  the range and the chroma upsampling at the stream's own siting.
  `VideoPlayer.acquireFramePlanes` is the second output beside `acquireFrame`,
  `VideoPlanesImage` draws it, and the desktop surface takes it where it is asked
  to. Everything that is not eight-bit 4:2:0 still arrives as RGBA.

  Measured on the same machine and file as above, in a window on a 2560x1440
  output, by Skiko's own frame counter. The runs were taken in pairs back to
  back, planes against `-Dskinema.planes=false`, because another build loaded
  the machine throughout (load 9 to 13 on 8 cores), so each pair is a ratio
  and none of the figures is a benchmark. Software decode drew 26 and 30
  frames a second from RGBA and 54 and 53 from planes. VAAPI drew 36 and 43
  from RGBA and 56 and 59 from planes. With no window, a reader was handed 31
  to 55 RGBA frames a second over three runs and 59 to 60 in planes. Under a
  heavier load (11 to 20) software read 7 from RGBA against 16 and 25 from
  planes, and the two VAAPI pairs read 30 against 30 and 45 against 56. So on
  that machine
  planes bring a 4K60 file to about its own rate in a window, on either
  decoder, where RGBA does not.

  What it costs. A picture drawn from planes is not the RGBA one to the pixel:
  the shader interpolates chroma where swscale repeats each sample over the
  four pixels it serves. Measured on a test pattern, that is a little over one
  level of 255 on average at 1080p and at 4K, and as much as the whole step
  on the pixel beside a hard edge of colour, which a small synthetic picture
  is mostly made of (5.8 on average at 128x96). And a frame
  drawn from planes is good for the draw that took it and no longer, since
  its buffers are written again, where an RGBA image is a copy of its own.
  The interop issue stays open for the download, which is what is left of
  what a VAAPI frame costs.

- TTML / SMPTE-TT / DFXP: **reachable, and deferred past 1.0 by scope rather
  than by cost.** FFmpeg has a TTML encoder and muxer and no decoder, which
  reads as "not possible without a subsystem" and is wrong. What is already
  there: the stream demuxes (TTML in mp4 arrives as `stpp` / `codec_name=ttml`,
  each packet a complete XML document), fixtures are GENERATABLE by the CLI
  (`-c:s ttml`), so the rule that fixtures are built at test time is met with
  no special machinery, unlike the closed captions of M20, whose generator
  had to write A53 bytes into a bitstream by hand. A standalone `.ttml` file is
  refused as input, so external files would need their own reader; on the JVM
  that is a text file.

  What is missing is one thing: a TTML to ASS converter, which is how FFmpeg's
  own text decoders work and what a `ttmldec` would be. It needs no dependency
  here, since `javax.xml.stream` is in the standard library, and would be pure
  Kotlin, testable with no natives, which is the shape section 3 keeps the
  Libav facade for.

  The cost is the specification's breadth: time expressions (frames against
  `ttp:frameRate`, ticks against `ttp:tickRate`, three `ttp:timeBase` values),
  a referential and inheritable style cascade with regions layered over it, and
  regions mapped onto ASS positioning, which is lossy in a way that has to be
  decided rather than derived.

  **The gate is scope.** "TTML in general" is a trap: a file using a feature
  the converter does not map renders WRONG rather than not at all, which is the
  shape refused everywhere else here, and the same reason M20 rejected supporting
  only the closed captions that ride as a container track. A defensible version
  picks one profile, IMSC1 text or EBU-TT-D, and refuses the rest by name.
  Tracked in the subtitle coverage issue, open and marked for help.

- HDR: PQ and HLG are tone-mapped to SDR in software on the RGBA path
  (ToneMap.kt), detected by color_trc, swscaled to 16-bit RGBA, then
  inverse-EOTF -> extended-Reinhard knee against BT.2408 diffuse white
  -> BT.2020->709 -> sRGB, all LUT-driven so the hot loop carries no
  per-pixel pow. The avfilter+tonemap route (zimg/libplacebo) was
  rejected on bundle size and the no-GPU rule; the BT.2020 matrix has
  been honored since M8. The two aesthetic knobs are the diffuse-white
  and assumed-peak nits in ToneMap.kt. Future: BT.2446 Method A and
  hue-preserving gamut compression for fidelity. Native-HDR passthrough
  needs Wayland colour-management plus a 10-bit Compose/Skia path and
  stays out of scope.
