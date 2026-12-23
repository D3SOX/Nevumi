package me.d3sox.nevumi.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ForwardingExtractor
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.MpegAudioUtil
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp3.Mp3Extractor
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException

/**
 * Media3's extractors, but with exact positions in MP3 files while [enabled]. Media3 cuts the delay of the MP3 decoder from the
 * start of a song, although a new Android decoder already did. After a seek it also estimates the time from the size of the file,
 * which is off by up to a tenth of a second towards the end of a song.
 */
@UnstableApi
internal class ExactMp3Extractors(private val sources: DataSource.Factory, private val enabled: () -> Boolean) : ExtractorsFactory {
    private val extractors = DefaultExtractorsFactory()
    override fun createExtractors(): Array<Extractor> = extractors.createExtractors()
    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> {
        val created = extractors.createExtractors(uri, responseHeaders)
        if (!enabled()) return created
        // Counting frames reads the file up to the new position, which is quick on a device and slow over a network.
        val frames = Mp3Frames(uri, sources).takeIf { uri.scheme in listOf(null, "file", "content") }
        return created.map { if (it is Mp3Extractor) ExactMp3Extractor(it, frames) else it }.toTypedArray()
    }
}

@UnstableApi
private class ExactMp3Extractor(extractor: Mp3Extractor, private val frames: Mp3Frames?) : ForwardingExtractor(extractor) {
    private var input: ExtractorInput? = null
    private var sought = false
    private var correctionUs = 0L

    override fun init(output: ExtractorOutput) = super.init(object : ExtractorOutput by output {
        override fun track(id: Int, type: Int): TrackOutput = CorrectedTrack(output.track(id, type))
        override fun seekMap(seekMap: SeekMap) {
            frames?.firstPosition = seekMap.getSeekPoints(0).first.position
            output.seekMap(seekMap)
        }
    })
    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        this.input = input
        return super.read(input, seekPosition)
    }
    override fun seek(position: Long, timeUs: Long) {
        sought = timeUs > 0
        correctionUs = 0
        super.seek(position, timeUs)
    }

    private inner class CorrectedTrack(track: TrackOutput) : ForwardingTrackOutput(track) {
        override fun format(format: Format) = super.format(if (format.encoderDelay <= DECODER_DELAY) format else format.buildUpon()
            .setEncoderDelay(format.encoderDelay - DECODER_DELAY).setEncoderPadding(format.encoderPadding + DECODER_DELAY).build())

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            if (sought) {
                sought = false
                correctionUs = input?.let { frames?.timeUs(it.position - size - offset) }?.minus(timeUs) ?: 0
            }
            super.sampleMetadata(timeUs + correctionUs, flags, size, offset, cryptoData)
        }
    }

    private companion object {
        /** In samples, LAME_TO_DECODED_PCM_TRIM_OFFSET_SAMPLES in Media3. */
        const val DECODER_DELAY = 529
    }
}

/** Counts the frames of an MP3 file to tell when the one at a position plays. */
@UnstableApi
private class Mp3Frames(private val uri: Uri, private val sources: DataSource.Factory) {
    var firstPosition: Long? = null
    /** Where the last count ended, so seeking on continues from there. */
    private var countedPosition = 0L
    private var countedUs = 0.0

    /** The time of the frame that starts at [position], or null when the file is not a plain row of frames up to there. */
    fun timeUs(position: Long): Long? {
        val start = firstPosition ?: return null
        if (position - start > LONGEST) return null
        if (countedPosition !in start..position) { countedPosition = start; countedUs = 0.0 }
        return try {
            DataInputStream(DataSourceInputStream(sources.createDataSource(), DataSpec(uri, countedPosition, C.LENGTH_UNSET.toLong())).buffered(BUFFER))
                .use { countTo(position, it) }
            countedUs.toLong().takeIf { countedPosition == position }
        } catch (_: IOException) { null }
    }

    private fun countTo(position: Long, file: DataInputStream) {
        val header = MpegAudioUtil.Header()
        while (countedPosition < position && header.setForHeaderData(file.readInt())) {
            val rest = header.frameSize - 4
            if (file.skipBytes(rest) < rest) throw EOFException()
            countedPosition += header.frameSize
            countedUs += header.samplesPerFrame * 1_000_000.0 / header.sampleRate
        }
    }

    private companion object {
        const val BUFFER = 256 * 1024
        /** Counting longer files would hold up a seek, and Automix leaves them alone anyway: 20 minutes at 320 kbit/s. */
        const val LONGEST = 48_000_000L
    }
}
