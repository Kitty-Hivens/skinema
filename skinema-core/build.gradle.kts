import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import org.gradle.process.ExecOperations
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import javax.inject.Inject

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.maven.publish)
}

// The Android target needs an Android SDK to configure at all, and several
// places that build this project have none: the Alpine container the musl
// rows test in, the natives runners, the arm runner images. They pass
// -Pskinema.android=false and test the desktop alone. Opting out by name
// rather than by noticing a missing SDK, so a machine that was meant to
// build Android and cannot says so instead of quietly building less.
val androidTarget = providers.gradleProperty("skinema.android").map { it != "false" }.getOrElse(true)
if (androidTarget) apply(plugin = "com.android.kotlin.multiplatform.library")

/**
 * The Android suite's media, generated on the host by the ffmpeg CLI as the
 * desktop suite generates its own, and packaged into the test APK as
 * resources. Generated rather than committed for the reason the desktop
 * fixtures are: a test asserts on meaning (frame count, pts grid, a colour
 * within tolerance), and a file built from a stated recipe says what it
 * means. A host without the CLI fails here by name rather than skipping.
 */
abstract class AndroidFixtures : DefaultTask() {
    @get:Inject
    abstract val exec: ExecOperations

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val dir = outputDir.get().asFile.resolve("fixtures").apply { mkdirs() }
        fun ffmpeg(name: String, vararg args: String) {
            exec.exec {
                commandLine(listOf("ffmpeg", "-hide_banner", "-loglevel", "error", "-y") + args + dir.resolve(name).path)
            }
        }
        val red = arrayOf("-f", "lavfi", "-i", "color=c=red:s=320x240:r=30:d=1")
        ffmpeg("red-h264.mp4", *red, "-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "10", "-bf", "0")
        ffmpeg(
            "green-vp9.webm", "-f", "lavfi", "-i", "color=c=0x00FF00:s=320x240:r=15:d=1",
            "-c:v", "libvpx-vp9", "-pix_fmt", "yuv420p", "-g", "5",
        )
        // FLV, which Media3 reads and the platform extractor does not: a
        // switch has to judge a file by the engine that will play it.
        ffmpeg("red.flv", *red, "-c:v", "libx264", "-pix_fmt", "yuv420p", "-f", "flv")
        // 5.1 Vorbis with sound in the centre channel alone. The platform
        // decoder hands it out in Vorbis order, where the centre is second;
        // played in the order Media3 asks for, it is third.
        ffmpeg(
            "centre-5.1.ogg", "-f", "lavfi",
            "-i", "aevalsrc=0|0|0.5*sin(440*2*PI*t)|0|0|0:c=5.1:s=48000:d=1",
            "-c:a", "libvorbis",
        )
        // AV1, which this decade's phones mostly decode in software alone: the
        // hardware policy's REQUIRE case.
        ffmpeg(
            "blue-av1.mp4", "-f", "lavfi", "-i", "color=c=blue:s=160x120:r=15:d=1",
            "-c:v", "libaom-av1", "-cpu-used", "8", "-pix_fmt", "yuv420p",
        )
        // As a live muxer writes it: no duration in the header, so a reader
        // learns how long it is only by reaching the end.
        ffmpeg(
            "green-live.webm", "-f", "lavfi", "-i", "color=c=0x00FF00:s=320x240:r=15:d=1",
            "-c:v", "libvpx-vp9", "-pix_fmt", "yuv420p", "-g", "5", "-f", "webm", "-live", "1",
        )
        // Picture and sound muxed as a live stream is, to be read forward only
        // the way a consumer's stream would hand it over.
        ffmpeg(
            "live-with-sound.mkv", "-f", "lavfi", "-i", "testsrc2=s=320x240:r=30:d=3",
            "-f", "lavfi", "-i", "sine=f=440:sample_rate=48000:d=3",
            "-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "30", "-bf", "0", "-c:a", "aac", "-shortest",
            "-live", "1",
        )
        // HD converted with the BT.709 matrix, once tagged and once not: the
        // untagged file is the geometry rule's case.
        val blueHd = arrayOf(
            "-f", "lavfi", "-i", "color=c=0x2050C0:s=1280x720:r=30:d=0.2",
            "-vf", "scale=out_color_matrix=bt709:out_range=tv", "-c:v", "libx264", "-pix_fmt", "yuv420p",
        )
        ffmpeg("blue-hd-tagged.mp4", *blueHd, "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709")
        ffmpeg("blue-hd-untagged.mp4", *blueHd)
        ffmpeg("sine-aac.m4a", "-f", "lavfi", "-i", "sine=f=440:sample_rate=48000:d=1", "-c:a", "aac")
        ffmpeg(
            "tone-flac24.flac", "-f", "lavfi", "-i", "sine=f=440:sample_rate=44100:d=1",
            "-ac", "2", "-c:a", "flac", "-sample_fmt", "s32", "-bits_per_raw_sample", "24",
        )
        ffmpeg(
            "red-with-sound.mp4", *red, "-f", "lavfi", "-i", "sine=f=440:sample_rate=48000:d=1",
            "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest",
        )
        ffmpeg(
            "long-with-sound.mp4", "-f", "lavfi", "-i", "testsrc2=s=320x240:r=30:d=4",
            "-f", "lavfi", "-i", "sine=f=440:sample_rate=48000:d=4",
            "-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "30", "-bf", "0", "-c:a", "aac", "-shortest",
        )
        // Red on the left, blue on the right, then tagged with a display
        // rotation, so which way a frame arrives turned is readable off it.
        ffmpeg(
            "split.mp4", "-f", "lavfi", "-i", "color=c=red:s=160x240:r=30:d=1",
            "-f", "lavfi", "-i", "color=c=blue:s=160x240:r=30:d=1",
            "-filter_complex", "hstack", "-c:v", "libx264", "-pix_fmt", "yuv420p",
        )
        ffmpeg("split-rot90.mp4", "-display_rotation", "90", "-i", dir.resolve("split.mp4").path, "-c", "copy")
        // Two cues with a gap between them, so a clear is observable as well
        // as a cue: side-loaded as it is, and muxed into the two containers
        // that carry text tracks most often.
        val srt = dir.resolve("subs.srt")
        srt.writeText("1\n00:00:00,000 --> 00:00:01,500\nHello\n\n2\n00:00:02,000 --> 00:00:04,000\nWorld\n\n")
        val long = dir.resolve("long-with-sound.mp4").path
        ffmpeg("subs.mkv", "-i", long, "-i", srt.path, "-map", "0", "-map", "1", "-c", "copy", "-c:s", "srt", "-metadata:s:s:0", "language=eng")
        // Neither a picture nor a sound: a container that opens and has nothing
        // in it to play.
        ffmpeg("only-subs.mkv", "-i", srt.path, "-c:s", "srt")
        // The three animated image formats, ten frames at 10 fps each, for the
        // Android frame source.
        val anim = arrayOf("-f", "lavfi", "-i", "testsrc2=s=160x120:r=10:d=1")
        ffmpeg("anim.gif", *anim, "-loop", "0")
        ffmpeg("anim.apng", *anim, "-plays", "0", "-f", "apng")
        ffmpeg("anim.webp", *anim, "-c:v", "libwebp_anim", "-loop", "0", "-lossless", "1")
        // Red, green, blue, a tenth of a second each: what a frame source has
        // to get right (order, timing, colour) readable off three frames.
        val rgb = arrayOf(
            "-f", "lavfi", "-i", "color=c=red:s=64x48:r=10:d=0.1",
            "-f", "lavfi", "-i", "color=c=lime:s=64x48:r=10:d=0.1",
            "-f", "lavfi", "-i", "color=c=blue:s=64x48:r=10:d=0.1",
            "-filter_complex", "[0][1][2]concat=n=3:v=1",
        )
        // A palette built from the frames, since GIF's default one has two bits
        // of blue and turns pure blue into 170; and passthrough, or the
        // constant-rate logic drops the concat's last frame and the file holds two.
        ffmpeg(
            "rgb.gif", *rgb.dropLast(2).toTypedArray(),
            "-filter_complex", "[0][1][2]concat=n=3:v=1,split[a][b];[a]palettegen[p];[b][p]paletteuse",
            "-loop", "0", "-fps_mode", "passthrough",
        )
        ffmpeg("rgb.apng", *rgb, "-plays", "0", "-fps_mode", "passthrough", "-f", "apng")
        ffmpeg("rgb.webp", *rgb, "-c:v", "libwebp_anim", "-loop", "0", "-lossless", "1", "-fps_mode", "passthrough")
        // The tenth frame of each testsrc2 animation as ffmpeg composes it, raw
        // RGBA: the reference the Android composer is held to, on files whose
        // frames depend on the ones before them.
        for (format in listOf("gif", "apng", "webp")) {
            ffmpeg(
                "anim-$format-last.rgba", "-i", dir.resolve("anim.$format").path,
                "-vf", "select=eq(n\\,9)", "-frames:v", "1", "-f", "rawvideo", "-pix_fmt", "rgba",
            )
        }
        ffmpeg("still.jpg", "-f", "lavfi", "-i", "color=c=red:s=64x48", "-frames:v", "1")
        ffmpeg("still.png", "-f", "lavfi", "-i", "color=c=blue:s=64x48", "-frames:v", "1")
        // Red over blue, for which way up a drawn picture lands, and red at half
        // opacity, for whether its alpha comes back straight.
        ffmpeg(
            "split-v.png", "-f", "lavfi", "-i", "color=c=red:s=64x24", "-f", "lavfi", "-i", "color=c=blue:s=64x24",
            "-filter_complex", "vstack", "-frames:v", "1",
        )
        ffmpeg("half-red.png", "-f", "lavfi", "-i", "color=c=red@0.5:s=64x48,format=rgba", "-frames:v", "1")
        ffmpeg("subs-movtext.mp4", "-i", long, "-i", srt.path, "-map", "0", "-map", "1", "-c", "copy", "-c:s", "mov_text")
        // Two sound tracks of different shapes, stereo at 48 kHz and mono at
        // 44.1 kHz, so a switch between them reopens a sink while it plays.
        ffmpeg(
            "two-sounds.mp4", "-f", "lavfi", "-i", "testsrc2=s=160x120:r=30:d=4",
            "-f", "lavfi", "-i", "sine=f=440:sample_rate=48000:d=4", "-f", "lavfi", "-i", "sine=f=880:sample_rate=44100:d=4",
            "-map", "0", "-map", "1", "-map", "2", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "30",
            "-c:a", "aac", "-ac:a:0", "2", "-ac:a:1", "1",
        )
        // Two titled chapters over a second of picture, in each container that
        // carries them, read back against what was written. The .m4a is sound
        // alone, for the audio decoder.
        val meta = dir.resolve("chapters.txt")
        meta.writeText(
            ";FFMETADATA1\n[CHAPTER]\nTIMEBASE=1/1000\nSTART=0\nEND=500\ntitle=Intro\n" +
                "[CHAPTER]\nTIMEBASE=1/1000\nSTART=500\nEND=1000\ntitle=Drop\n",
        )
        for (ext in listOf("mp4", "mov", "mkv", "webm")) {
            val codec = if (ext == "webm") arrayOf("-c:v", "libvpx-vp9") else arrayOf("-c:v", "libx264", "-pix_fmt", "yuv420p")
            ffmpeg(
                "chapters.$ext", "-f", "lavfi", "-i", "color=c=red:s=64x48:r=10:d=1", "-i", meta.path,
                "-map", "0:v", "-map_chapters", "1", *codec,
            )
        }
        ffmpeg("chapters.m4a", "-f", "lavfi", "-i", "sine=f=440:sample_rate=48000:d=1", "-i", meta.path, "-map", "0:a", "-map_chapters", "1", "-c:a", "aac")
        // Nero's list alone, and the QuickTime track alone, from the mp4 with
        // the other one renamed out of the way: a reader that finds either one
        // has to be reading that one.
        val both = dir.resolve("chapters.mp4").readBytes()
        dir.resolve("chapters-nero.mp4").writeBytes(renamed(both, "tref", "free"))
        dir.resolve("chapters-track.mp4").writeBytes(renamed(both, "chpl", "free"))
    }

    /** [bytes] with the first box named [from] renamed to [to], size unchanged: a box a reader then skips. */
    private fun renamed(bytes: ByteArray, from: String, to: String): ByteArray {
        val name = from.toByteArray(Charsets.ISO_8859_1)
        val at = (4 until bytes.size - 4).first { i -> (0 until 4).all { bytes[i + it] == name[it] } }
        return bytes.copyOf().also { to.toByteArray(Charsets.ISO_8859_1).copyInto(it, at) }
    }
}

/**
 * The media the GraalVM check decodes. Generated by the ffmpeg CLI like the
 * suite's own fixtures, and for the same reason: a file built from a stated
 * recipe says what it means. A host without the CLI fails here by name.
 */
abstract class NativeCheckFixtures : DefaultTask() {
    @get:Inject
    abstract val exec: ExecOperations

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val dir = outputDir.get().asFile.apply { mkdirs() }
        val picture = arrayOf("-f", "lavfi", "-i", "testsrc2=s=160x120:r=30:d=2")
        val sound = arrayOf("-f", "lavfi", "-i", "sine=f=440:sample_rate=48000:d=2")
        fun ffmpeg(name: String, vararg args: String) {
            exec.exec {
                commandLine(
                    listOf("ffmpeg", "-hide_banner", "-loglevel", "error", "-y") + args + dir.resolve(name).path,
                )
            }
        }
        ffmpeg(
            "fixture.mp4", *picture, *sound,
            "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-g", "30", "-bf", "0",
            "-c:a", "aac", "-shortest",
        )
        // The same material as a live muxer writes it, for the forward-only
        // path: no duration up front, and an index a reader meets as it goes.
        // An mp4 cannot serve that: its index sits at the end of the file.
        ffmpeg(
            "live.mkv", *picture, *sound,
            "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-g", "10", "-bf", "0",
            "-c:a", "flac", "-shortest", "-live", "1",
        )
    }
}

/**
 * The clips the graphics card check carries: one for each thing a card is
 * asked to decode, and the ones that change on the way, which is where drivers
 * were found to fall over. Numbered, since they are checked in this order and
 * the plain ones should have been written down before the rest.
 */
abstract class GpuCheckClips : DefaultTask() {
    @get:Inject
    abstract val exec: ExecOperations

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val dir = outputDir.get().asFile.apply { mkdirs() }
        fun ffmpeg(name: String, vararg args: String) {
            exec.exec {
                commandLine(listOf("ffmpeg", "-hide_banner", "-loglevel", "error", "-y") + args + dir.resolve(name).path)
            }
        }
        fun picture(size: String, seconds: String = "3") = arrayOf("-f", "lavfi", "-i", "testsrc2=s=$size:r=30:d=$seconds")
        val h264 = arrayOf("-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p", "-g", "30", "-bf", "2")
        val hevc = arrayOf("-c:v", "libx265", "-preset", "veryfast", "-x265-params", "log-level=error:keyint=30", "-tag:v", "hvc1")
        val av1 = arrayOf("-c:v", "libaom-av1", "-usage", "realtime", "-cpu-used", "8", "-row-mt", "1", "-b:v", "6M", "-pix_fmt", "yuv420p", "-g", "30")

        ffmpeg("01-h264-1080p.mp4", *picture("1920x1080"), *h264)
        ffmpeg("02-h264-1366x768.mp4", *picture("1366x768"), *h264)
        ffmpeg("03-h264-4k.mp4", *picture("3840x2160", "1.5"), *h264)
        ffmpeg("04-hevc-1080p.mp4", *picture("1920x1080"), *hevc, "-pix_fmt", "yuv420p")
        ffmpeg("05-hevc-10bit-1080p.mp4", *picture("1920x1080"), *hevc, "-pix_fmt", "yuv420p10le")
        ffmpeg(
            "06-vp9-1080p.webm", *picture("1920x1080"),
            "-c:v", "libvpx-vp9", "-deadline", "realtime", "-cpu-used", "7", "-row-mt", "1", "-b:v", "6M", "-g", "30", "-pix_fmt", "yuv420p",
        )
        ffmpeg("07-av1-1080p.mp4", *picture("1920x1080"), *av1)
        // In 4:4:4, which no ordinary card decodes: it has to be let go of and played by the CPU.
        ffmpeg("08-h264-444.mp4", *picture("1280x720"), "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv444p", "-g", "30")

        fun joined(name: String, extension: String, coder: Array<String>, vararg sizes: String) {
            val parts = sizes.mapIndexed { i, size -> "part$i.$extension".also { ffmpeg(it, *picture(size, "1"), *coder) } }
            val list = dir.resolve("parts.txt")
            list.writeText(parts.joinToString("\n") { "file '$it'" })
            ffmpeg(name, "-f", "concat", "-safe", "0", "-i", list.path, "-c", "copy")
            (parts.map(dir::resolve) + list).forEach { it.delete() }
        }
        joined("09-h264-changes-size.mkv", "ts", h264, "640x360", "1280x720", "640x360", "1920x1080")
        joined("10-av1-grows.mkv", "mkv", av1, "640x360", "1280x720", "1920x1080", "640x360")
    }
}

val androidFixtures = tasks.register<AndroidFixtures>("androidFixtures") {
    outputDir.set(layout.buildDirectory.dir("generated/androidFixtures"))
}

kotlin {
    // Build on the JDK the team actually runs; emit bytecode for the floor.
    // The floor is 22: java.lang.foreign went final there and the bindings
    // use nothing newer.
    jvmToolchain(25)
    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_22)
        }
    }

    if (androidTarget) {
        extensions.configure<KotlinMultiplatformAndroidLibraryTarget>("android") {
            namespace = "dev.hivens.skinema"
            // 37.2 rather than 37, because Compose 1.13.0's Android artifacts
            // require 37.1 or later and a bare compileSdk = 37 reads as 37.0,
            // which the aar metadata check refuses. A minor API level is only
            // reachable through this block in AGP 9.
            compileSdk {
                version = release(37) {
                    minorApiLevel = 2
                }
            }
            // ImageReader with usage flags, Bitmap.wrapHardwareBuffer and the
            // platform Opus encoder all arrive at 29, and nothing needs more.
            minSdk = 29
            compilerOptions {
                jvmTarget.set(JvmTarget.JVM_17)
            }
            // The decoders are MediaCodec, which only a device or an emulator
            // has, so the Android suite runs there rather than on the host.
            withDeviceTest {
                instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
            }
        }
    }

    compilerOptions {
        // VideoPlayer, VideoDecoder, AudioDecoder and MediaWriter are expect
        // classes, each actualized by its platform's engine (ROADMAP M23).
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    sourceSets {
        // The API every platform shares. Only JVM-family targets ever depend
        // on it, so it keeps JDK types such as Path and AutoCloseable rather
        // than retreating to what common Kotlin offers.
        val jvmSharedMain by creating {
            dependsOn(commonMain.get())
        }
        jvmMain.get().dependsOn(jvmSharedMain)
        if (androidTarget) {
            getByName("androidMain") {
                dependsOn(jvmSharedMain)
                dependencies {
                    implementation(libs.media3.exoplayer)
                    implementation(libs.media3.inspector)
                }
            }
            getByName("androidDeviceTest") {
                resources.srcDir(androidFixtures)
                dependencies {
                    implementation(libs.kotlin.test.junit)
                    implementation(libs.androidx.test.runner)
                    implementation(libs.androidx.test.junit)
                }
            }
        }
        jvmTest.dependencies {
            implementation(libs.kotlin.test)
        }
    }
}

// Keep the (source-less) Java compile tasks on the same floor, or the
// Kotlin plugin's JVM-target consistency check fails the build.
tasks.withType<JavaCompile>().configureEach {
    options.release.set(22)
}

// The bindings are valid for exactly one set of FFmpeg soname majors
// (LibavLibrary), and the natives ride their own version line, so the two
// coordinates are coupled but a build cannot see it: Gradle resolves them
// independently and a stale natives pin fails at RUNTIME, per platform, down a
// fail-closed path a consumer may never notice. This constraint puts the
// coupling in the published metadata, so bumping the library raises the natives
// with it, and it holds for the classifier form the natives are consumed as.
//
// `strictly`, not `require`. Both pin the version a consumer gets by default,
// but `require` is a floor: it blocks only the downgrade half, so a consumer
// naming a bundle from a LATER FFmpeg line silently keeps it, and that is the
// direction the breakage actually comes from: the library asks for the
// soname majors of its own line and finds none of them. `strictly` turns that
// into a resolution conflict at build time instead of a load failure at
// runtime. A range would be worse still: it resolves to whatever revision is
// newest at build time, a version no release note paired with this library,
// changing under an unedited consumer build, and it admits prereleases.
//
// A consumer who deliberately wants another bundle (a locally built one, a
// repack under test) declares their own `version { strictly("...") }`, which
// wins: a strict version in the consuming build outranks one arriving through
// a published module's constraint. `resolutionStrategy.force` works too. The
// runtime still refuses a mismatched soname major either way, so overriding
// buys a different bundle, not a different set of majors.
//
// On the jvm target's runtime only. The natives are the desktop engine, and a
// target that does not load them must not carry a constraint naming them.
val nativesVersion: String = providers.gradleProperty("nativesVersion").get()

dependencies {
    constraints {
        add("jvmMainRuntimeOnly", "dev.hivens:skinema-natives") {
            version { strictly(nativesVersion) }
            because(
                "this skinema version binds the soname majors that skinema-natives $nativesVersion carries; " +
                    "a bundle from another FFmpeg line cannot load",
            )
        }
    }
}

tasks.named<Test>("jvmTest") {
    useJUnitPlatform()
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

// -- GraalVM native-image check ----------------------------------------------
//
// The check program (src/jvmTest, dev.hivens.skinema.check.NativeCheck) built
// as a native image against this module's jar and the metadata it ships, then
// run. That is what a consumer's native build sees, so a foreign shape, an
// upcall target or a JDK entry missing from the metadata fails here instead of
// at the consumer. Not part of `check`: an image takes minutes to build.
//
// Needs GraalVM, taken from GRAALVM_HOME, then JAVA_HOME, then the JVM Gradle
// itself runs on, which on a machine whose JDK 25 is a GraalVM needs no
// configuration at all.
val graalHome = providers.environmentVariable("GRAALVM_HOME")
    .orElse(providers.environmentVariable("JAVA_HOME"))
    .orElse(providers.systemProperty("java.home"))

val windowsHost = System.getProperty("os.name").lowercase().contains("windows")

val nativeCheckImage = layout.buildDirectory.file(
    if (windowsHost) "native-check/skinema-check.exe" else "native-check/skinema-check",
)

/**
 * The media the check decodes, generated as the suite's fixtures are: a file
 * with picture and sound, and the same material muxed as a live stream is
 * written, with no duration up front, for the forward-only path. An mp4 will
 * not do for that one: its index sits at the end of the file, so a reader that
 * cannot seek never finds it.
 */
val nativeCheckFixture = tasks.register<NativeCheckFixtures>("nativeCheckFixture") {
    group = "verification"
    description = "Generate the short clips the native-image check decodes."
    outputDir.set(layout.buildDirectory.dir("native-check/fixtures"))
}

/**
 * What the check program runs on: this module's jar (so the metadata is read
 * the way a consumer reads it, out of the jar's META-INF) plus the test
 * classes, and deliberately not the test frameworks, whose own jars carry
 * native-image metadata that has nothing to do with this.
 */
val nativeCheckClasspath = files(
    tasks.named("jvmJar"),
    kotlin.targets.getByName("jvm").compilations.getByName("test").output.classesDirs,
    configurations.named("jvmRuntimeClasspath"),
)

val nativeCheckBuild = tasks.register<Exec>("nativeCheckBuild") {
    group = "verification"
    description = "Build the check program as a GraalVM native image."
    dependsOn(tasks.named("jvmTestClasses"))
    // Locals, not script-level references: a task action cannot carry the
    // build script object into the configuration cache.
    val classpath = nativeCheckClasspath
    val image = nativeCheckImage
    val home = graalHome
    val windows = windowsHost
    inputs.files(classpath)
    inputs.property("graalvmHome", home)
    // The whole directory: the build writes shared pieces next to the
    // executable, and a missing one has to trigger a rebuild.
    outputs.dir(layout.buildDirectory.dir("native-check"))
    doFirst {
        val nativeImage = File(home.get(), if (windows) "bin/native-image.cmd" else "bin/native-image")
        check(nativeImage.exists()) {
            "no native-image at $nativeImage, point GRAALVM_HOME at a GraalVM or run Gradle on one"
        }
        (this as Exec).commandLine(
            nativeImage.absolutePath,
            "--enable-native-access=ALL-UNNAMED",
            // No --no-fallback: GraalVM 25 builds no fallback images at all,
            // and passing it only earns a deprecation warning. An image that
            // wrapped a JVM would prove nothing about the metadata, so if an
            // older GraalVM is ever used here the flag comes back.
            "-cp", classpath.asPath,
            "-o", image.get().asFile.absolutePath.removeSuffix(".exe"),
            "dev.hivens.skinema.check.NativeCheckKt",
        )
    }
}

tasks.register<Exec>("nativeCheck") {
    group = "verification"
    description = "Run the check program as a GraalVM native image."
    dependsOn(nativeCheckBuild, nativeCheckFixture)
    val image = nativeCheckImage
    val fixtures = nativeCheckFixture.map { it.outputDir.get().asFile }
    doFirst {
        (this as Exec).commandLine(
            image.get().asFile.absolutePath,
            // The JDK's audio stack loads libjsound through java.home, which a
            // native image does not set, and the build writes that library next
            // to the executable. Without this the sink refuses to open and the
            // JavaSound half of the metadata goes unexercised, and it is also
            // what a consumer using this sink has to do (see the README).
            "-Djava.home=" + image.get().asFile.parentFile.absolutePath,
            fixtures.get().absolutePath,
        )
    }
}

// -- The graphics card check -------------------------------------------------------
//
// The program in src/jvmTest (dev.hivens.skinema.check.GpuCheck) as a folder
// somebody without Java or ffmpeg unpacks and starts: the image, the clips, the
// natives as they are on Central, and a page that says what it does. Built on
// the system it is for, as every native image is. On Windows CI keeps the zip.

val gpuCheckDir = layout.buildDirectory.dir("gpu-check")

val gpuCheckClips = tasks.register<GpuCheckClips>("gpuCheckClips") {
    group = "verification"
    description = "Generate the clips the graphics card check decodes."
    outputDir.set(gpuCheckDir.map { it.dir("clips") })
}

val gpuCheckBuild = tasks.register<Exec>("gpuCheckBuild") {
    group = "verification"
    description = "Build the graphics card check as a GraalVM native image."
    dependsOn(tasks.named("jvmTestClasses"))
    val classpath = nativeCheckClasspath
    val image = gpuCheckDir.map { it.dir("image") }
    val home = graalHome
    val windows = windowsHost
    // What the program calls in Windows beyond what the library's own metadata names.
    val metadata = layout.projectDirectory.dir("src/gpuCheckImage")
    inputs.files(classpath)
    inputs.dir(metadata)
    inputs.property("graalvmHome", home)
    outputs.dir(image)
    doFirst {
        val folder = image.get().asFile.apply { mkdirs() }
        (this as Exec).commandLine(
            File(home.get(), if (windows) "bin/native-image.cmd" else "bin/native-image").absolutePath,
            "--enable-native-access=ALL-UNNAMED",
            "-H:+UnlockExperimentalVMOptions",
            "-H:ConfigurationFileDirectories=" + metadata.asFile.absolutePath,
            "-cp", classpath.asPath,
            "-o", File(folder, "skinema-gpu-check").absolutePath,
            "dev.hivens.skinema.check.GpuCheckKt",
        )
    }
}

// The bundle a consumer gets, from where a consumer gets it. The decode tier,
// which is LGPL and carries its licences. -PgpuCheckBundle=<folder> takes one
// that is not published instead: natives nobody has run on a card are tried
// there first.
val gpuCheckPlatform = when {
    windowsHost -> "windows-x64"
    System.getProperty("os.name").lowercase().contains("mac") -> "macos-arm64"
    else -> "linux-x64"
}
val gpuCheckNatives = configurations.create("gpuCheckNatives") { isTransitive = false }
dependencies { gpuCheckNatives("dev.hivens:skinema-natives:$nativesVersion:decode-$gpuCheckPlatform") }

val gpuCheckFolder = tasks.register<Sync>("gpuCheckFolder") {
    group = "verification"
    description = "Lay out the graphics card check as it is handed to somebody."
    into(gpuCheckDir.map { it.dir("skinema-gpu-check") })
    from(gpuCheckBuild) { include("*.exe", "*.dll", "*.so", "*.dylib", "skinema-gpu-check") }
    from(gpuCheckClips) { into("clips") }
    val tried = providers.gradleProperty("gpuCheckBundle").orNull?.let { rootProject.file(it) }
    if (tried == null) {
        val archives = objects.fileCollection().from(gpuCheckNatives)
        from({ archives.map(::zipTree) }) {
            include("dev/hivens/skinema/natives/**")
            eachFile { path = (if ("/licenses/" in path) "licenses/" else "libs/") + name }
            includeEmptyDirs = false
        }
    } else {
        // A copy passes over a folder that is not there without a word.
        check(tried.resolve("index.txt").isFile) { "no natives bundle in $tried" }
        from(tried) {
            exclude("licenses/**")
            into("libs")
        }
        from(tried.resolve("licenses")) { into("licenses") }
    }
    // An image made on Windows leans on Microsoft's runtime, which most
    // machines have and a fresh one may not. The JDK carries the copies that
    // may be handed on.
    if (windowsHost) from(graalHome.map { "$it/bin" }) { include("vcruntime140*.dll", "msvcp140*.dll") }
    // The image has the JDK's own code in it, and the JDK's texts refer to each
    // other by folder, so theirs keep the folders they come in.
    from(rootProject.file("LICENSE")) {
        into("licenses")
        rename { "skinema-LICENSE" }
    }
    from(graalHome.map { home -> listOf("LICENSE.txt", "LICENSE_NATIVEIMAGE.txt", "THIRD_PARTY_LICENSE.txt").map { "$home/$it" } }) {
        into("licenses/java")
    }
    from(graalHome.map { "$it/legal" }) {
        include("java.base/**", "java.desktop/**")
        into("licenses/java")
    }
    from("src/gpuCheck")
    val said = providers.gradleProperty("gpuCheckVersion").orElse("a local build")
    inputs.property("version", said)
    val versionFile = gpuCheckDir.map { it.file("skinema-gpu-check/version.txt") }
    val javaLicence = gpuCheckDir.map { it.file("skinema-gpu-check/licenses/java/java.base/LICENSE") }
    doLast {
        versionFile.get().asFile.writeText(said.get() + "\n")
        // A copy passes over what is not there without a word.
        check(javaLicence.get().asFile.isFile) { "the GraalVM this was built with has no licence texts in its legal folder" }
    }
}

tasks.register<Zip>("gpuCheckZip") {
    group = "verification"
    description = "Pack the graphics card check into one file."
    from(gpuCheckFolder) { into("skinema-gpu-check") }
    destinationDirectory.set(gpuCheckDir)
    archiveFileName.set("skinema-gpu-check-$gpuCheckPlatform.zip")
}

/**
 * The same program on the JVM under the native-image tracing agent, writing
 * what it observed to build/native-agent. The libav and libass surface is
 * generated from the bindings and never needs recording; what this is for is
 * the JDK's own entries, which differ per platform: JavaSoundSink's reach
 * into java.desktop. The entries kept in the test resources came from here.
 */
tasks.register<Exec>("nativeAgentRun") {
    group = "verification"
    description = "Run the check program on the JVM under the native-image agent."
    dependsOn(tasks.named("jvmTestClasses"), nativeCheckFixture)
    // An Exec rather than a JavaExec, because the JVM has to be the GraalVM
    // the agent ships with rather than whichever JDK the toolchain picked.
    val classpath = nativeCheckClasspath
    val home = graalHome
    val output = layout.buildDirectory.dir("native-agent").get().asFile.absolutePath
    val fixtures = nativeCheckFixture.map { it.outputDir.get().asFile }
    inputs.files(classpath)
    outputs.dir(layout.buildDirectory.dir("native-agent"))
    doFirst {
        val java = File(home.get(), if (windowsHost) "bin/java.exe" else "bin/java")
        check(File(java.parentFile, "native-image").exists() || File(java.parentFile, "native-image.cmd").exists()) {
            "$java is not a GraalVM, and the tracing agent ships with no other JDK"
        }
        (this as Exec).commandLine(
            java.absolutePath,
            "--enable-native-access=ALL-UNNAMED",
            "-agentlib:native-image-agent=config-output-dir=$output",
            "-cp", classpath.asPath,
            "dev.hivens.skinema.check.NativeCheckKt",
            fixtures.get().absolutePath,
        )
    }
}

mavenPublishing {
    pom {
        description.set("Video decoding for the JVM: FFmpeg through hand-written FFM bindings, paced RGBA frames out.")
    }
}
