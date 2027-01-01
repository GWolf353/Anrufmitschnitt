/*
 * ShizuCallRecorder: FOSS Call recording powered through ADB/Shizuku!
 *  Copyright (C) 2026-present kitsumed (Med)
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 *
 *  Modified on 2026-12-23, 2026-12-30 and 2027-01-01 in a fork: smoother and adjustable automatic gain control that looks ahead,
 *  no boost for line noise before the first word, no ducking with separate channels.
 */

package com.kitsumed.shizucallrecorder.services.shell.recording.processing

import com.kitsumed.shizucallrecorder.services.shell.recording.AudioConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * A VAD based audio ducker paired with an Auto-Gain Control (AGC) compressor.
 *
 * Independently measures the RMS of two audio streams, applies AGC to normalize volume levels,
 * and applies a dynamic ducking envelope to a stream when voice activity is detected on the opposing stream.
 *
 * FORK: blocks are held back for [LOOK_AHEAD_BLOCKS] before they are written, so the gain is already right when a word starts.
 * Hand in blocks with [push] and take the finished ones with [poll].
 */
class PcmVadDuckingProcessor(maxGainDb: Int) {

    companion object {
        // AGC Parameters
        /**
         * Target RMS level the AGC attempts to reach for speech.
         * Math: 20 * log10(2500 / 32767) = -22.3 dBFS
         * 32767 is the maximum amplitude for 16-bit PCM audio (Short.MAX_VALUE)
         */
        private const val TARGET_RMS = 2500f
        /**
         * Minimum audio volume multiplier; acts as a compressor floor to actively reduce loud audio.
         * Math: 20 * log10(0.4) = -8.0 dB
         */
        private const val MIN_AGC_GAIN = 0.4f
        /**
         * FORK: blocks below this RMS never change the gain, the last gain is held instead.
         * The original returned to unity gain here, which cut off the end of every quiet syllable.
         * Math: 20 * log10(12 / 32767) = -68.7 dBFS
         */
        private const val AGC_GATE_RMS = 12f
        /** FORK: how much a block must exceed the background noise before the AGC follows it (+6 dB). */
        private const val AGC_SPEECH_TO_NOISE = 2.0f

        // FORK: Finding the first word. Until then the stream only carries line noise, which must not be mistaken for quiet speech.
        /**
         * Loudest level that line noise may be raised to while nobody speaks.
         * About as quiet as the noise between the words of a normally loud caller. With -56 dBFS it clearly stood out.
         * Math: 20 * log10(5 / 32767) = -76.3 dBFS
         */
        private const val QUIET_NOISE_RMS = 5f
        /** The background noise is the level that 20 % of the last 1.5 seconds stayed below. */
        private const val NOISE_WINDOW_BLOCKS = 1_500 / AudioConfig.BLOCK_DURATION_MS
        /** Speech is searched in the last 240 ms. */
        private const val SPEECH_WINDOW_BLOCKS = 240 / AudioConfig.BLOCK_DURATION_MS
        /** Blocks that must stand out from the noise, about 120 ms. Clicks and breaths are shorter. */
        private const val SPEECH_MIN_BLOCKS = 6
        /** Speech rises and falls quickly. Noise that is suddenly switched on is louder than before, but steady. */
        private const val SPEECH_MOVEMENT_FAST = 1.5f
        private const val SPEECH_MOVEMENT_SLOW = 1.35f
        /** After this long without speech the gain fades back to the level used for line noise. */
        private const val LONG_PAUSE_BLOCKS = 2_000 / AudioConfig.BLOCK_DURATION_MS
        /** Factor per block for that fade, about 30 dB per second. */
        private const val LONG_PAUSE_FADE = 0.93f

        /** FORK: how many blocks the gain looks ahead (400 ms). The recording itself does not get longer or shorter. */
        const val LOOK_AHEAD_BLOCKS = 400 / AudioConfig.BLOCK_DURATION_MS
        /** FORK: time constant for following a rising speech level. */
        private const val LEVEL_ATTACK_MS = 60f
        /** FORK: time constant for following a falling speech level. Slow, so syllables and pauses do not pump. */
        private const val LEVEL_RELEASE_MS = 1500f
        private val LEVEL_ATTACK = 1f - exp(-AudioConfig.BLOCK_DURATION_MS / LEVEL_ATTACK_MS)
        private val LEVEL_RELEASE = 1f - exp(-AudioConfig.BLOCK_DURATION_MS / LEVEL_RELEASE_MS)

        // Limiter Parameters
        /** FORK: highest sample value the AGC may produce, about -1.4 dBFS. */
        private const val PEAK_LIMIT = 28_000f
        /** FORK: a gain reduction is completed within the first 2 ms of a block. */
        private const val GAIN_DOWN_SAMPLES = AudioConfig.SAMPLE_RATE / 500

        // Ducking & VAD Parameters
        /**
         * The attenuation multiplier applied to a ducked stream.
         * Math: 20 * log10(0.45) = -7.0 dB
         */
        private const val TARGET_DUCKING_MULTIPLIER = 0.45f
        /**
         * Absolute minimum RMS threshold to differentiate ambient line noise from actual audio.
         * Math: 20 * log10(55 / 32767) = -55.5 dBFS
         */
        private const val BASE_NOISE_FLOOR = 55f
        /**
         * Signal-to-Noise Ratio proxy required to classify a sound as dynamic speech rather than drone noise.
         * Math: 20 * log10(1.5) = +3.5 dB SNR
         */
        private const val SNR_VOICE_THRESHOLD = 1.5f
        /** Slow adaptation rate to raise the noise floor during continuous sounds (e.g., hums, music). */
        private const val NOISE_ADAPTATION_UP = 0.005f
        /** Fast adaptation rate to drop the noise floor during natural speech pauses. */
        private const val NOISE_ADAPTATION_DOWN = 0.1f


        // --- Envelope Timing Constants ---
        /** Ducking fade-out duration. Fast enough to catch syllables without causing digital clicks. */
        private const val ATTACK_MS = 20
        /** Duration to maintain ducking to bridge the micro-pauses between spoken words. */
        private const val HOLD_MS = 400
        /** Ducking fade-in duration. Smooth linear recovery to prevent volume pumping artifacts. */
        private const val RELEASE_MS = 200

        private const val ATTACK_SAMPLES = (ATTACK_MS * AudioConfig.SAMPLE_RATE) / 1000
        private const val HOLD_SAMPLES = (HOLD_MS * AudioConfig.SAMPLE_RATE) / 1000
        private const val RELEASE_SAMPLES = (RELEASE_MS * AudioConfig.SAMPLE_RATE) / 1000
        private const val ATTACK_STEP = (1.0f - TARGET_DUCKING_MULTIPLIER) / ATTACK_SAMPLES
        private const val RELEASE_STEP = (1.0f - TARGET_DUCKING_MULTIPLIER) / RELEASE_SAMPLES
    }

    /**
     * Represents the distinct phases of the ducking envelope.
     */
    private enum class DuckingState {
        IDLE, ATTACK, HOLD, RELEASE
    }

    private class StreamState(private val maxAgcGain: Float) {
        /** FORK: speech gate. Lowered for very high gains, otherwise speech quiet enough to need them would be skipped. */
        private val gateRms = min(AGC_GATE_RMS, TARGET_RMS / maxAgcGain / 2f)

        var backgroundNoiseRms = BASE_NOISE_FLOOR
        var vadActive = false

        /** FORK: smoothed speech level. 0 until the first speech was heard. */
        private var speechLevelRms = 0f
        /** FORK: levels of the last blocks. Blocks of digital silence are left out, they say nothing about the noise. */
        private val levels = FloatArray(NOISE_WINDOW_BLOCKS)
        private var levelCount = 0
        private val sorted = FloatArray(NOISE_WINDOW_BLOCKS)
        /** FORK: length of the current speech-like sound, in blocks. */
        private var speechRun = 0
        private var blocksWithoutSpeech = 0

        /** FORK: gain wanted for the newest block, before the peak limit. */
        var wantedGain = 1.0f
            private set
        /** FORK: gain of the last sample that was written, or 0 before the first one. */
        var currentAgcGain = 0f

        var state = DuckingState.IDLE
        var currentDuckingMultiplier = 1.0f
        var holdCounter = 0

        /**
         * Updates dynamic noise floor and calculates Signal-to-Noise Ratio (SNR) proxy for voice detection.
         */
        fun updateVad(rms: Float) {
            backgroundNoiseRms = if (rms > backgroundNoiseRms) {
                backgroundNoiseRms + (rms - backgroundNoiseRms) * NOISE_ADAPTATION_UP
            } else {
                backgroundNoiseRms + (rms - backgroundNoiseRms) * NOISE_ADAPTATION_DOWN
            }
            backgroundNoiseRms = max(backgroundNoiseRms, BASE_NOISE_FLOOR)

            val snr = rms / backgroundNoiseRms
            vadActive = snr > SNR_VOICE_THRESHOLD && rms > BASE_NOISE_FLOOR
        }

        /**
         * FORK: updates [wantedGain] with the level of the newest block.
         *
         * Follows the smoothed speech level instead of each 20 ms block, and holds the last gain during pauses.
         * Before the first word and in long pauses only the line noise is left, which is kept quiet.
         */
        fun updateAgc(rms: Float) {
            if (rms >= 1f) levels[levelCount++ % levels.size] = rms
            val noiseRms = if (levelCount == 0) 1f else sortLast(levels.size).let { sorted[it / 5] }

            val hadSpeech = speechLevelRms > 0f
            val isSpeechLike = rms > gateRms && rms > noiseRms * (if (hadSpeech) AGC_SPEECH_TO_NOISE else AGC_SPEECH_TO_NOISE * 1.5f)
            speechRun = if (isSpeechLike) speechRun + 1 else max(0, speechRun - 1)
            blocksWithoutSpeech = if (speechRun >= 3) 0 else blocksWithoutSpeech + 1

            if (!hadSpeech) {
                speechLevelRms = findFirstSpeech()
            } else if (isSpeechLike) {
                speechLevelRms += (rms - speechLevelRms) * (if (rms > speechLevelRms) LEVEL_ATTACK else LEVEL_RELEASE)
            }

            // The quietest of the last 200 ms notices at once when the noise gets louder.
            val steadyRms = if (levelCount == 0) 1f else { sortLast(200 / AudioConfig.BLOCK_DURATION_MS); sorted[0] }
            val quietGain = (QUIET_NOISE_RMS / max(noiseRms, steadyRms)).coerceIn(1f, maxAgcGain)
            wantedGain = if (speechLevelRms == 0f) {
                quietGain
            } else {
                val speechGain = (TARGET_RMS / speechLevelRms).coerceIn(MIN_AGC_GAIN, maxAgcGain)
                if (blocksWithoutSpeech > LONG_PAUSE_BLOCKS) max(min(speechGain, quietGain), min(speechGain, wantedGain * LONG_PAUSE_FADE)) else speechGain
            }
        }

        /**
         * FORK: returns the level of the first speech, or 0 as long as the last blocks do not look like speech.
         */
        private fun findFirstSpeech(): Float {
            if (levelCount < SPEECH_MIN_BLOCKS + 2) return 0f

            // The quietest and the loudest block are ignored. Otherwise the moment in which noise is switched on would count as movement.
            val runCount = sortLast(SPEECH_MIN_BLOCKS)
            val isSlowSpeech = speechRun >= SPEECH_MIN_BLOCKS && sorted[runCount - 2] > sorted[1] * SPEECH_MOVEMENT_SLOW

            val count = sortLast(SPEECH_WINDOW_BLOCKS)
            var first = 0
            while (first < count && (sorted[first] <= gateRms || sorted[first] <= sorted[1] * 2f)) first++
            val loudCount = count - first
            val isFastSpeech = loudCount > SPEECH_MIN_BLOCKS && sorted[count - 2] > sorted[first + 1] * SPEECH_MOVEMENT_FAST
            if (!isSlowSpeech && !isFastSpeech) return 0f

            if (loudCount == 0) first = count - 4
            var sumSquares = 0f
            for (i in first until count) sumSquares += sorted[i] * sorted[i]
            return sqrt(sumSquares / (count - first))
        }

        /**
         * FORK: puts the last [count] levels into [sorted], from quiet to loud, and returns how many there are.
         */
        private fun sortLast(count: Int): Int {
            val available = min(count, min(levelCount, levels.size))
            for (i in 0 until available) sorted[i] = levels[(levelCount - 1 - i) % levels.size]
            sorted.sort(0, available)
            return available
        }

        /** FORK: limits [wantedGain] so the block with this [peak] cannot clip. */
        fun gainFor(peak: Int): Float = if (peak > 0) min(wantedGain, PEAK_LIMIT / peak) else wantedGain
    }

    /**
     * FORK: one block that waits for its gain, or is ready to be written.
     */
    class Block internal constructor() {
        val primary: ByteBuffer = ByteBuffer.allocateDirect(AudioConfig.BLOCK_SIZE_BYTES).order(ByteOrder.nativeOrder())
        val secondary: ByteBuffer = ByteBuffer.allocateDirect(AudioConfig.BLOCK_SIZE_BYTES).order(ByteOrder.nativeOrder())
        var byteCount = 0
            internal set
        internal var primaryPeak = 0
        internal var secondaryPeak = 0
        internal var primaryVoice = false
        internal var secondaryVoice = false
    }

    /**
     * FORK: maximum volume multiplier, set by the user. The original uses a fixed 8.0 (+18 dB).
     * On a Pixel 10a the downlink is captured at the in-call volume, so it can need more.
     * Math: 10 ^ (24 / 20) = 15.8
     */
    private val maxAgcGain = 10f.pow(maxGainDb / 20f)

    private val primaryState = StreamState(maxAgcGain)
    private val secondaryState = StreamState(maxAgcGain)

    /** FORK: ring of blocks that are held back for looking ahead. */
    private val blocks = Array(LOOK_AHEAD_BLOCKS + 1) { Block() }
    private var firstBlock = 0
    private var blockCount = 0

    /** FORK: true while more blocks are needed before [poll] returns the next one. */
    val isLookingAhead: Boolean get() = blockCount <= LOOK_AHEAD_BLOCKS

    /**
     * FORK: copies and measures one block of both streams. The buffers can be reused afterwards.
     */
    fun push(primary: ByteBuffer, secondary: ByteBuffer, byteCount: Int) {
        require(primary.remaining() >= byteCount) { "Primary buffer is too small for $byteCount bytes." }
        require(secondary.remaining() >= byteCount) { "Secondary buffer is too small for $byteCount bytes." }
        check(blockCount < blocks.size) { "A finished block was not taken." }

        val block = blocks[(firstBlock + blockCount) % blocks.size]
        blockCount++
        block.byteCount = byteCount
        copyBlock(primary, block.primary, byteCount)
        copyBlock(secondary, block.secondary, byteCount)

        val sampleCount = byteCount / AudioConfig.PCM_BYTES_PER_SAMPLE
        val primaryShorts = block.primary.asShortBuffer()
        val secondaryShorts = block.secondary.asShortBuffer()

        // Calculate per-block RMS concurrently
        var primarySumSquares = 0L
        var secondarySumSquares = 0L
        var primaryPeak = 0
        var secondaryPeak = 0
        for (i in 0 until sampleCount) {
            val pSample = primaryShorts.get(i).toLong()
            val sSample = secondaryShorts.get(i).toLong()
            primarySumSquares += pSample * pSample
            secondarySumSquares += sSample * sSample
            primaryPeak = max(primaryPeak, abs(pSample.toInt()))
            secondaryPeak = max(secondaryPeak, abs(sSample.toInt()))
        }
        val primaryRms = sqrt((primarySumSquares / sampleCount.toDouble())).toFloat()
        val secondaryRms = sqrt((secondarySumSquares / sampleCount.toDouble())).toFloat()

        // Evaluate VAD and calculate the AGC gain per stream
        primaryState.updateVad(primaryRms)
        secondaryState.updateVad(secondaryRms)
        primaryState.updateAgc(primaryRms)
        secondaryState.updateAgc(secondaryRms)

        block.primaryPeak = primaryPeak
        block.secondaryPeak = secondaryPeak
        block.primaryVoice = primaryState.vadActive
        block.secondaryVoice = secondaryState.vadActive
    }

    /**
     * Returns the oldest block with cross-ducking and AGC normalization applied to both streams.
     *
     * @param allowDucking FORK: false when both sides are kept on separate channels, where ducking has no purpose.
     * @param drain FORK: true at the end of the recording, to get the held back blocks without waiting for new ones.
     * @return The finished block, valid until the next call of [push], or null if there is none.
     */
    fun poll(allowDucking: Boolean, drain: Boolean): Block? {
        if (blockCount == 0 || (isLookingAhead && !drain)) return null
        val block = blocks[firstBlock]
        firstBlock = (firstBlock + 1) % blocks.size
        blockCount--

        val sampleCount = block.byteCount / AudioConfig.PCM_BYTES_PER_SAMPLE
        val primaryShorts = block.primary.asShortBuffer()
        val secondaryShorts = block.secondary.asShortBuffer()

        // The gain already knows the newest block, the peak limit belongs to this one.
        val primaryGainEnd = primaryState.gainFor(block.primaryPeak)
        val secondaryGainEnd = secondaryState.gainFor(block.secondaryPeak)
        val primaryGainStart = if (primaryState.currentAgcGain > 0f) primaryState.currentAgcGain else primaryGainEnd
        val secondaryGainStart = if (secondaryState.currentAgcGain > 0f) secondaryState.currentAgcGain else secondaryGainEnd

        // Evaluate ducking logic (one source ducked over another)
        val primaryDuckRequested = allowDucking && block.secondaryVoice && !block.primaryVoice
        val secondaryDuckRequested = allowDucking && block.primaryVoice && !block.secondaryVoice

        // Force release resolves double-talk scenarios immediately
        val primaryForceRelease = block.primaryVoice
        val secondaryForceRelease = block.secondaryVoice

        // Apply sample-accurate envelopes
        for (i in 0 until sampleCount) {

            // Process Primary Stream
            processDuckingState(primaryState, primaryDuckRequested, primaryForceRelease)

            primaryState.currentAgcGain = rampGain(primaryGainStart, primaryGainEnd, i, sampleCount)

            // Combine the AGC boost with the Ducking attenuation
            val pFinalMultiplier = primaryState.currentAgcGain * primaryState.currentDuckingMultiplier

            // Apply multiplier and clamp to the 16-bit PCM max
            val pSample = primaryShorts.get(i).toInt()
            val pAdjusted = (pSample * pFinalMultiplier).toInt()
            // Write back the new audio sample
            primaryShorts.put(i, pAdjusted.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())

            // Process Secondary Stream
            processDuckingState(secondaryState, secondaryDuckRequested, secondaryForceRelease)

            secondaryState.currentAgcGain = rampGain(secondaryGainStart, secondaryGainEnd, i, sampleCount)

            val sFinalMultiplier = secondaryState.currentAgcGain * secondaryState.currentDuckingMultiplier
            val sSample = secondaryShorts.get(i).toInt()
            val sAdjusted = (sSample * sFinalMultiplier).toInt()
            secondaryShorts.put(i, sAdjusted.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
        }
        return block
    }

    /** FORK: copies [byteCount] bytes to the start of [target] without moving the position of [source]. */
    private fun copyBlock(source: ByteBuffer, target: ByteBuffer, byteCount: Int) {
        val view = source.duplicate()
        view.limit(view.position() + byteCount)
        target.clear()
        target.put(view)
        target.flip()
    }

    /**
     * FORK: gain for one sample. Rises evenly over the whole block, but drops within [GAIN_DOWN_SAMPLES].
     */
    private fun rampGain(start: Float, end: Float, index: Int, sampleCount: Int): Float {
        val steps = if (end < start) min(GAIN_DOWN_SAMPLES, sampleCount) else sampleCount
        return if (index + 1 >= steps) end else start + (end - start) * (index + 1) / steps
    }

    /**
     * Steps the state machine forward by a single sample.
     */
    private fun processDuckingState(stream: StreamState, duckRequest: Boolean, forceRelease: Boolean) {
        // Double-talk instantly breaks the ducking hold/attack phases
        if (forceRelease) {
            if (stream.state == DuckingState.ATTACK || stream.state == DuckingState.HOLD) {
                stream.state = DuckingState.RELEASE
            }
        } else if (duckRequest) {
            if (stream.state == DuckingState.IDLE || stream.state == DuckingState.RELEASE) {
                stream.state = DuckingState.ATTACK
            } else if (stream.state == DuckingState.HOLD) {
                stream.holdCounter = HOLD_SAMPLES
            }
        }

        when (stream.state) {
            DuckingState.IDLE -> {
                stream.currentDuckingMultiplier = 1.0f // No ducking applied, neutral volume
            }
            DuckingState.ATTACK -> {
                stream.currentDuckingMultiplier -= ATTACK_STEP // Fast fade-out to the target ducking multiplier
                if (stream.currentDuckingMultiplier <= TARGET_DUCKING_MULTIPLIER) {
                    stream.currentDuckingMultiplier = TARGET_DUCKING_MULTIPLIER
                    stream.state = DuckingState.HOLD
                    stream.holdCounter = HOLD_SAMPLES
                }
            }
            DuckingState.HOLD -> {
                stream.currentDuckingMultiplier = TARGET_DUCKING_MULTIPLIER // Maintain the target ducking multiplier
                if (!duckRequest) {
                    // Decrement hold counter only if no new duck request is present
                    stream.holdCounter--
                    if (stream.holdCounter <= 0) {
                        stream.state = DuckingState.RELEASE
                    }
                } else {
                    stream.holdCounter = HOLD_SAMPLES
                }
            }
            DuckingState.RELEASE -> {
                stream.currentDuckingMultiplier += RELEASE_STEP // Gradually restore volume to normal
                if (stream.currentDuckingMultiplier >= 1.0f) {
                    stream.currentDuckingMultiplier = 1.0f
                    stream.state = DuckingState.IDLE
                }
            }
        }
    }
}