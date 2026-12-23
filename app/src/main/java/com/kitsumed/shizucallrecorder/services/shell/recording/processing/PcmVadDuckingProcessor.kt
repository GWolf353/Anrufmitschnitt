/*
 * ShizuCallRecorder: FOSS Call recording powered through ADB/Shizuku!
 *  Copyright (C) 2026-present kitsumed (Med)
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 *
 *  Modified on 2026-12-23 in a fork: smoother and adjustable automatic gain control, no ducking with separate channels.
 */

package com.kitsumed.shizucallrecorder.services.shell.recording.processing

import com.kitsumed.shizucallrecorder.services.shell.recording.AudioConfig
import java.nio.ByteBuffer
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
        var speechLevelRms = 0f
        var agcNoiseRms = gateRms
        var currentAgcGain = 1.0f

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
         * FORK: calculates the gain for the end of the current block.
         *
         * Follows the smoothed speech level instead of each 20 ms block, and holds the last gain during pauses.
         * The peak of the block is already known, so the gain can be limited before anything clips.
         */
        fun nextAgcGain(rms: Float, peak: Int): Float {
            agcNoiseRms = if (rms < agcNoiseRms) {
                agcNoiseRms + (rms - agcNoiseRms) * NOISE_ADAPTATION_DOWN
            } else {
                agcNoiseRms + (rms - agcNoiseRms) * NOISE_ADAPTATION_UP
            }
            agcNoiseRms = max(agcNoiseRms, 1f)

            if (rms > gateRms && rms > agcNoiseRms * AGC_SPEECH_TO_NOISE) {
                speechLevelRms = when {
                    speechLevelRms == 0f -> rms
                    rms > speechLevelRms -> speechLevelRms + (rms - speechLevelRms) * LEVEL_ATTACK
                    else -> speechLevelRms + (rms - speechLevelRms) * LEVEL_RELEASE
                }
            }
            val wanted = if (speechLevelRms > 0f) {
                (TARGET_RMS / speechLevelRms).coerceIn(MIN_AGC_GAIN, maxAgcGain)
            } else {
                1.0f
            }
            return if (peak > 0) min(wanted, PEAK_LIMIT / peak) else wanted
        }
    }

    /**
     * FORK: maximum volume multiplier, set by the user. The original uses a fixed 8.0 (+18 dB).
     * On a Pixel 10a the downlink is captured at the in-call volume, so it can need more.
     * Math: 10 ^ (24 / 20) = 15.8
     */
    private val maxAgcGain = 10f.pow(maxGainDb / 20f)

    private val primaryState = StreamState(maxAgcGain)
    private val secondaryState = StreamState(maxAgcGain)

    /**
     * Processes identical blocks of PCM audio concurrently, applying cross-ducking and AGC normalization.
     *
     * @param allowDucking FORK: false when both sides are kept on separate channels, where ducking has no purpose.
     */
    fun process(primary: ByteBuffer, secondary: ByteBuffer, byteCount: Int, allowDucking: Boolean = true) {
        require(primary.remaining() >= byteCount) { "Primary buffer is too small for $byteCount bytes." }
        require(secondary.remaining() >= byteCount) { "Secondary buffer is too small for $byteCount bytes." }
        val sampleCount = byteCount / AudioConfig.PCM_BYTES_PER_SAMPLE

        val primaryShorts = primary.asShortBuffer()
        val secondaryShorts = secondary.asShortBuffer()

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

        val primaryGainStart = primaryState.currentAgcGain
        val secondaryGainStart = secondaryState.currentAgcGain
        val primaryGainEnd = primaryState.nextAgcGain(primaryRms, primaryPeak)
        val secondaryGainEnd = secondaryState.nextAgcGain(secondaryRms, secondaryPeak)

        // Evaluate ducking logic (one source ducked over another)
        val primaryDuckRequested = allowDucking && secondaryState.vadActive && !primaryState.vadActive
        val secondaryDuckRequested = allowDucking && primaryState.vadActive && !secondaryState.vadActive

        // Force release resolves double-talk scenarios immediately
        val primaryForceRelease = primaryState.vadActive
        val secondaryForceRelease = secondaryState.vadActive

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