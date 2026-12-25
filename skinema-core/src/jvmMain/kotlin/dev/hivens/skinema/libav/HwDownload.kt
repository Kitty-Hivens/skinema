package dev.hivens.skinema.libav

/**
 * Which way a device's pictures come down to system memory: through FFmpeg's
 * transfer, or by mapping the surface and reading it where it lies.
 *
 * Which is faster belongs to the driver and the hardware, so it is measured
 * rather than assumed. On VAAPI the transfer has the driver copy the picture
 * out first (`vaGetImage`), because some devices map their surfaces into
 * memory that is slow to read. On others that copy is the slow part: an Intel
 * Iris Xe brought a 4K picture down in 24 ms by transfer and in 10 ms mapped,
 * to the same bytes.
 *
 * The first picture goes by transfer and is not timed, since it pays for
 * everything that is set up once. The next ones alternate, [SAMPLES] each
 * way, and the faster way is kept. A device that will not map at all is
 * never asked again.
 */
internal class HwDownload(mayMap: Boolean) {

    enum class Way { TRANSFER, MAPPED }

    // Whether mapping is still a way at all: false for a device that is not
    // to be mapped, and for one that refused.
    private var canMap = mayMap
    private var settled: Way? = if (mayMap) null else Way.TRANSFER
    private var warmedUp = false
    private val transferNanos = ArrayList<Long>(SAMPLES)
    private val mappedNanos = ArrayList<Long>(SAMPLES)

    /** Pictures that came down mapped. */
    var mappedPictures = 0
        private set

    /** The way to bring the next picture down. */
    fun next(): Way = settled ?: when {
        !warmedUp -> Way.TRANSFER
        mappedNanos.size <= transferNanos.size -> Way.MAPPED
        else -> Way.TRANSFER
    }

    /** What a picture brought down [way] cost, to the RGBA and not only to system memory: a mapped one is read as it is converted. */
    fun took(way: Way, nanos: Long) {
        if (way == Way.MAPPED) mappedPictures++
        if (settled != null) return
        if (!warmedUp) {
            warmedUp = true
            return
        }
        (if (way == Way.MAPPED) mappedNanos else transferNanos) += nanos
        if (mappedNanos.size >= SAMPLES && transferNanos.size >= SAMPLES) {
            settled = if (mappingIsFaster(transferNanos, mappedNanos)) Way.MAPPED else Way.TRANSFER
        }
    }

    /**
     * Forgets the timings taken so far and opens the choice again, a choice
     * already made included: what a picture is brought down into has changed,
     * and with it what one costs. A device that cannot map stays as it is.
     */
    fun restartSampling() {
        if (!canMap) return
        settled = null
        transferNanos.clear()
        mappedNanos.clear()
    }

    /** The device refused a mapping of a picture it then transferred. */
    fun refuseMapping() {
        canMap = false
        settled = Way.TRANSFER
    }

    private companion object {
        const val SAMPLES = 3
    }
}

/**
 * Whether mapping beat the transfer by enough to be worth leaving FFmpeg's own
 * way: a tenth, on the best of each. The best and not the mean, because one
 * picture that met a collection or a busy device says nothing about the way.
 * No more than a tenth, because what is timed is the whole picture, and the
 * conversion that both ways share is most of it.
 */
internal fun mappingIsFaster(transferNanos: List<Long>, mappedNanos: List<Long>): Boolean =
    mappedNanos.min() * 10 <= transferNanos.min() * 9
