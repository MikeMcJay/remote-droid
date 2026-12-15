package com.mikemcjay.remotedroid.player

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import com.mikemcjay.remotedroid.aap.AapProtocol
import com.mikemcjay.remotedroid.server.StreamHub

/**
 * Plays raw PCM16 audio frames streamed from a remote RemoteDroid phone host over WebSocket.
 */
class RemoteAudioPlayer {
    companion object {
        private const val TAG = "RemoteAudioPlayer"
    }

    private data class TrackKey(
        val channelId: Int,
        val sampleRate: Int,
        val channels: Int
    )

    private val lock = Any()
    private val tracks = HashMap<TrackKey, AudioTrack>()

    fun playAudioPacket(packet: ByteArray) {
        val header = StreamHub.parseAudioPacketHeader(packet) ?: return
        val key = TrackKey(header.channelId, header.sampleRate, header.channels)
        val track = synchronized(lock) {
            tracks[key] ?: createTrackLocked(key)
        } ?: return

        runCatching {
            track.write(
                packet,
                header.pcmOffset,
                header.pcmLength,
                AudioTrack.WRITE_NON_BLOCKING
            )
        }.onFailure { err ->
            Log.w(TAG, "AudioTrack write failed: ${err.message}")
        }
    }

    private fun createTrackLocked(key: TrackKey): AudioTrack? {
        // Release any stale track for the same AAP channel whose format changed.
        val iterator = tracks.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key.channelId == key.channelId) {
                releaseQuietly(entry.value)
                iterator.remove()
            }
        }

        val isStereo = key.channels >= 2
        val channelMask = if (isStereo) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val contentType = if (key.channelId == AapProtocol.CH_AUDIO_MEDIA) {
            AudioAttributes.CONTENT_TYPE_MUSIC
        } else {
            AudioAttributes.CONTENT_TYPE_SPEECH
        }
        val bytesPerFrame = if (isStereo) 4 else 2
        val minBuf = AudioTrack.getMinBufferSize(
            key.sampleRate,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast((key.sampleRate / 5) * bytesPerFrame)

        return runCatching {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(contentType)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(key.sampleRate)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(minBuf * 2)
                .build()
            track.play()
            tracks[key] = track
            track
        }.onFailure { err ->
            Log.w(TAG, "Failed to create AudioTrack ($key): ${err.message}")
        }.getOrNull()
    }

    fun release() {
        val copy = synchronized(lock) {
            val values = tracks.values.toList()
            tracks.clear()
            values
        }
        copy.forEach(::releaseQuietly)
    }

    private fun releaseQuietly(track: AudioTrack) {
        runCatching {
            track.pause()
            track.flush()
            track.release()
        }
    }
}
