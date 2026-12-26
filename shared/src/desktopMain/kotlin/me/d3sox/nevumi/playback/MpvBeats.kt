package me.d3sox.nevumi.playback

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketException
import kotlin.concurrent.thread
import kotlin.math.pow

/**
 * Measures the bass of what mpv plays. mpv only tells the newest result of a filter, and just some 20 times a second, which misses
 * most beats. So FFmpeg sends every result with its time in the song to a socket that only this computer can reach.
 */
internal class MpvBeats : AutoCloseable {
    val meter = BeatMeter()
    private val socket = DatagramSocket(0, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))

    /**
     * Measures a copy of the audio and passes the original on untouched. FFmpeg 6 measures only once for each piece of audio it gets,
     * so the pieces have to be shorter than what is measured at a time.
     */
    val filter = "asetnsamples=n=128:p=0,asplit[main][copy];[main]asetnsamples=n=1024:p=0;" +
        "[copy]aresample=$SAMPLE_RATE,aformat=channel_layouts=mono,lowpass=f=$BEAT_BASS_HZ:p=1,lowpass=f=$BEAT_BASS_HZ:p=1," +
        "asetnsamples=n=${SAMPLE_RATE * BEAT_WINDOW_MS / 1_000}:p=0,astats=metadata=1:reset=1:measure_perchannel=none:measure_overall=RMS_level," +
        "ametadata=print:key=$LEVEL:direct=1:file='udp\\://127.0.0.1\\:${socket.localPort}',anullsink"

    init {
        thread(isDaemon = true, name = "nevumi-beats") {
            val packet = DatagramPacket(ByteArray(1_024), 1_024)
            var seconds: Double? = null
            try {
                while (true) {
                    socket.receive(packet)
                    String(packet.data, 0, packet.length, Charsets.US_ASCII).lineSequence().forEach { line ->
                        if (TIME in line) seconds = line.substringAfter(TIME).trim().toDoubleOrNull()
                        // Packets can overtake each other, so each time only counts for one level.
                        else if (line.startsWith("$LEVEL=")) seconds?.let { start ->
                            // Silence has a level of "-inf", which is no number to Kotlin.
                            val decibels = line.substringAfter('=').trim().toDoubleOrNull() ?: Double.NEGATIVE_INFINITY
                            val bass = 10.0.pow(decibels / 20)
                            // Any program on this computer can send something here, and a "NaN" would stay in the average for good.
                            if (start.isFinite() && bass.isFinite()) meter.add(start * 1_000, bass)
                            seconds = null
                        }
                    }
                }
            } catch (_: SocketException) { }
        }
    }

    override fun close() = socket.close()

    private companion object {
        const val SAMPLE_RATE = 8_000
        const val LEVEL = "lavfi.astats.Overall.RMS_level"
        const val TIME = "pts_time:"
    }
}
