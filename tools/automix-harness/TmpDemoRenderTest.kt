package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.filter.PcmFilterFactory
import com.sedmelluq.discord.lavaplayer.format.StandardAudioDataFormats
import com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler
import com.sedmelluq.discord.lavaplayer.player.DefaultAudioPlayerManager
import com.sedmelluq.discord.lavaplayer.source.local.LocalAudioSourceManager
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException
import com.sedmelluq.discord.lavaplayer.track.AudioPlaylist
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import com.sedmelluq.discord.lavaplayer.track.playback.MutableAudioFrame
import dev.arbjerg.lavalink.api.IPlayer
import java.io.File
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test

class TmpDemoRenderTest {
    private fun load(m: DefaultAudioPlayerManager, f: File): AudioTrack {
        val fut = CompletableFuture<AudioTrack>()
        m.loadItem(f.absolutePath, object : AudioLoadResultHandler {
            override fun trackLoaded(track: AudioTrack) { fut.complete(track) }
            override fun playlistLoaded(playlist: AudioPlaylist) { fut.completeExceptionally(IllegalStateException()) }
            override fun noMatches() { fut.completeExceptionally(IllegalStateException("missing")) }
            override fun loadFailed(exception: FriendlyException) { fut.completeExceptionally(exception) }
        })
        return fut.get(30, TimeUnit.SECONDS)
    }

    private fun <T : Enum<T>> pick(all: Array<T>, wire: (T) -> String, name: String): T = all.first { wire(it) == name }

    /** MIX_JOBS = "outName,pairDir,volume,eq,filter,effect;..." */
    @Test
    fun render() {
        val dir = System.getenv("MIX_DIR")
        for ((n, job) in System.getenv("MIX_JOBS").split(";").withIndex()) {
            val p = job.split(",")
            val axes = ResolvedAxes(
                pick(VolumeMode.entries.toTypedArray(), { it.wireName }, p[2]),
                pick(EqMode.entries.toTypedArray(), { it.wireName }, p[3]),
                pick(FilterMode.entries.toTypedArray(), { it.wireName }, p[4]),
                pick(EffectMode.entries.toTypedArray(), { it.wireName }, p[5]),
            )
            renderOne(8800L + n, File("$dir/${p[1]}/a.wav"), File("$dir/${p[1]}/b.wav"), File("$dir/${System.getenv("MIX_OUTDIR")}/${p[0]}.pcm"), axes)
        }
    }

    private fun renderOne(guild: Long, a: File, b: File, raw: File, axes: ResolvedAxes) {
        val fmt = StandardAudioDataFormats.DISCORD_PCM_S16_LE
        val manager = DefaultAudioPlayerManager().apply {
            registerSourceManager(LocalAudioSourceManager()); configuration.outputFormat = fmt
        }
        val config = MixerConfig().apply {
            crossfadeEnabled = true; crossfadeMs = 8000; fadeInMs = 0; maskMs = 0
            crossfadeMode = CrossfadeMode.AUTOMIX
            silenceSkipEnabled = true
        }
        val cap = TransitionLogCapture(guild, debug = false)
        val pool = Executors.newFixedThreadPool(2)
        val mixer = GuildMixer(guild, manager, config, pool)
        if (System.getenv("MIX_AUTO") == null) mixer.forcedAxesForTest = axes
        val player = manager.createPlayer()
        try {
            player.setFilterFactory(PcmFilterFactory { _, _, d -> mutableListOf(mixer.newFilter(d)) })
            val ip = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(IPlayer::class.java)) { _, m, args ->
                when (m.name) {
                    "getGuildId" -> guild; "getAudioPlayer" -> player; "getTrack" -> player.playingTrack
                    "isPlaying" -> player.playingTrack != null
                    "play" -> { player.playTrack(args!![0] as AudioTrack); null }
                    "stop" -> { player.stopTrack(); null }
                    else -> null
                }
            } as IPlayer
            mixer.attachMain(ip)
            val ta = load(manager, a); val tb = load(manager, b)
            val idB = tb.identifier; val idA = ta.identifier
            player.playTrack(ta)
            mixer.queueNext(CompletableFuture.completedFuture(tb))
            pool.execute {
                try {
                    var n = 0
                    while (!(AnalysisCaches.trim.contains(idB) && AnalysisCaches.bpmHead.contains(idB)) && n++ < 120) {
                        mixer.analyzeBlocking(tb.makeClone()); Thread.sleep(1000)
                    }
                } catch (e: Throwable) { println("ANALYZE_B_FAILED $e") }
            }
            val t0 = System.nanoTime()
            while (System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(240)) {
                mixer.poll(); Thread.sleep(200)
                if (AnalysisCaches.trim.contains(idB) && AnalysisCaches.bpmHead.contains(idB) && AnalysisCaches.featuresHead.contains(idB) &&
                    AnalysisCaches.bpmTail.contains(idA) && AnalysisCaches.featuresTail.contains(idA)) break
            }
            println("WAITED ${axes.describe()} ${(System.nanoTime() - t0) / 1e9}s")
            // Jump to 40 s before the end so only the transition is rendered; analysis is already cached.
            ta.position = (ta.duration - 40_000L).coerceAtLeast(0L)
            val frame = MutableAudioFrame(ByteBuffer.allocate(fmt.maximumChunkSize()))
            val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(6)
            var frames = 0L; var handed = false; var bytes = 0L; var handedAt = 0L
            raw.outputStream().buffered().use { o ->
                while (System.nanoTime() < deadline) {
                    if (!handed && player.playingTrack != null && player.playingTrack !== ta) { handed = true; handedAt = bytes; println("HANDOFF at ${bytes / 192000.0}s") }
                    Thread.sleep(20)
                    if (player.provide(frame)) {
                        if (frame.dataLength > 0) { o.write(frame.data, 0, frame.dataLength); bytes += frame.dataLength }
                        frames++; mixer.drain(); if (frames % 5L == 0L) mixer.poll()
                    } else { mixer.poll(); Thread.sleep(1) }
                    if (handed && bytes - handedAt > 12 * 192000L) break
                }
            }
            cap.messages.filter { it.second.startsWith("crossfade guild") || it.second.contains("axes") }.forEach { println("LOG ${it.second.replace(Regex("outgoing=\\{[^}]*\\}|incoming=\\{[^}]*\\}"), "")}") }
            println("RENDERED ${axes.describe()} handed=$handed seconds=${bytes / 192000.0}")
        } finally {
            mixer.destroy(); player.destroy(); manager.shutdown(); pool.shutdownNow()
        }
    }
}
