package dev.hivens.skinema.libav

/**
 * Hardware-decode policy for a [VideoDecoder] / player.
 *
 * [OFF] is pure software decode -- the historical behaviour and the only
 * CI-tested path (a headless runner has no GPU). [AUTO] tries the
 * platform's GPU decoder (VAAPI/NVDEC on Linux, D3D11VA/DXVA2 on Windows,
 * VideoToolbox on macOS) and falls back to software per file when no
 * device or codec support is present. That fallback is decided at the open
 * or, at the latest, before the first frame: a device can accept a stream
 * and its hwaccel still fail to initialise for it, and a decoder with no
 * software path of its own (FFmpeg's AV1) is then replaced by the software
 * one before anything was shown. A device can also take the stream, set its
 * decoder up and then refuse every picture, as an Intel GPU does over VAAPI
 * with a JPEG in 4:4:4. Decoding moves to software before the first frame
 * there too, whichever decoder it is, and what was read is handed over
 * rather than read again.
 *
 * A stream whose pictures change size or format on the way is offered to the
 * device again at each change, as a file of its own would be, so it can leave
 * the device for a stretch and come back.
 *
 * Past the first frame the fallback happens again, for a different reason and
 * on different terms. A device that refuses a picture with others already shown
 * hands over to software, which goes back to the keyframe before and shows
 * nothing twice, or on a stream that reads forward only carries on from the
 * next keyframe. A device can also go on accepting packets and stop handing
 * finished pictures back, and under [AUTO] a picture that cannot be downloaded
 * off the device costs that picture alone: the screen keeps the frame it has
 * and decoding continues (see [LostPictureException]). Three of those in a row
 * is a device that has stopped answering, and the session moves to software the
 * same way, which [dev.hivens.skinema.player.VideoPlayer.hardwareActive] reports
 * by going false. Three
 * sessions losing a device in one process and no later decoder is offered one,
 * since by then the machine has said what it can do.
 *
 * [REQUIRE] turns every one of those into a hard failure, at each moment: a
 * file that cannot decode on the GPU surfaces as
 * [dev.hivens.skinema.player.VideoPlayer.State.Failed], or, for a player's
 * [dev.hivens.skinema.player.VideoPlayer.setSource], as a refused switch, and
 * the first refused download fails rather than costing a frame. The moments
 * past the open are the ones that matter in practice, since they are past
 * every check the open could make.
 *
 * Hardware frames are downloaded to a software format and run through the
 * existing swscale chokepoint, so the RGBA8888 output contract is
 * unchanged whichever path a frame took.
 *
 * The device may decode with a different decoder than software would:
 * libdav1d (AV1) and libvpx (8-bit VP8/VP9) have no hardware path, so the
 * device is offered FFmpeg's own decoder for those codecs. A VP8/VP9 stream
 * carrying webm alpha stays on libvpx, because the GPU would drop the alpha:
 * it decodes in software under [AUTO] and fails under [REQUIRE]. A build
 * without libvpx reads that alpha nowhere, so there the stream is offered to
 * the device like any other.
 */
enum class HwAccel { OFF, AUTO, REQUIRE }
