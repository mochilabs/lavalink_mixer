package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.player.AudioPlayer
import com.sedmelluq.discord.lavaplayer.track.AudioTrack

/**
 * Per-chunk gains. [main] and [sub] are the products the simple mix path uses;
 * the automix chain needs the fader (fade/duck) and normalization parts apart
 * because the dry cut and the effect send sit between them. The faders include the announcement duck;
 * [duckFrom] to [duck] is its move over this chunk, for effect tails, which bypass the faders.
 */
data class Gains(
    val main: Float,
    val sub: Float,
    val mainFader: Float = main,
    val mainNorm: Float = 1f,
    val subFader: Float = sub,
    val subNorm: Float = 1f,
    val duckFrom: Float = 1f,
    val duck: Float = 1f,
)

/**
 * How a crossfade is built. [SIMPLE] is a plain timed fade; [AUTOMIX] reads tempo, key, and
 * energy of both tracks, beat-matches when it can, and picks volume/EQ/filter/effect modes per pair.
 */
enum class CrossfadeMode(val wireName: String) {
    SIMPLE("simple"),
    AUTOMIX("automix");

    companion object {
        fun fromWire(raw: String): CrossfadeMode? = entries.firstOrNull { it.wireName.equals(raw, ignoreCase = true) }
    }
}

enum class PlaybackState { IDLE, PLAYING, ARMED, NO_NEXT }

/**
 * One concurrent `mode=parallel` TTS overlay. Each slot owns its own
 * secondary [AudioPlayer] and [SiphonQueue]; its decoded PCM is summed into
 * the main chain by [MixerFilter] alongside the (single) crossfade sub.
 * The [ramp] fades the slot in/out on start/finish so a parallel overlay
 * never clicks; the music duck level is handled by [GuildMixer]'s shared
 * mainGain, not per-slot.
 */
class OverlaySlot(
    val id: Long,
    val player: AudioPlayer,
    val siphon: SiphonQueue,
    val channel: AnnounceChannel = AnnounceChannel.BOTH,
) {
    @Volatile var track: AudioTrack? = null
    @Volatile var active: Boolean = false
    val ramp: GainRamp = GainRamp(0f)
}

class MixerBusyException(message: String) : RuntimeException(message)

/** The guild mixer was destroyed; nothing may create players on it any more. */
class MixerDestroyedException(message: String) : RuntimeException(message)

/** The overlay ended, failed, or was cancelled between playTrack and its start check; retrying would replay it. */
class OverlayStartAbortedException(message: String) : RuntimeException(message)
