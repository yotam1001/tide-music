"""Makes one variant of the iPhone player and lets two tests tell what it does."""
import io, subprocess, sys
E='mobile/shared/src/iosMain/kotlin/tide/player/IosAudioEngine.kt'; T='mobile/shared/src/iosTest/kotlin/tide/player/IosPlaybackTest.kt'
v=sys.argv[1]
if v=='old': subprocess.check_call(['git','rm','-rq','mobile/shared/src']); subprocess.check_call(['git','checkout','02394487','--','mobile/shared/src'])
def ed(f,a,b):
    s=io.open(f,encoding='utf-8').read(); assert s.count(a)==1,(a,s.count(a)); io.open(f,'w',encoding='utf-8').write(s.replace(a,b))
if v=='noairplay': ed(E,'AVQueuePlayer().apply { allowsExternalPlayback = false }','AVQueuePlayer()')
if v=='oldhurry': ed(E,'!wanted || song.item == null || song.seekTarget != null','!wanted || !song.ready || song.seekTarget != null')
ed(E,'    /** Volumes of the players in use','    internal fun probeAt() = current?.item?.currentTime()?.ms()\n\n    internal fun probe() = listOfNotNull(current, leaving).joinToString(" | ") { "${it.track.videoId} state ${it.player?.timeControlStatus} rate ${it.player?.rate} at ${it.item?.currentTime()?.ms()} seek ${it.seekTarget} ahead ${it.aheadMs} ready ${it.ready} len ${it.durationMs} hurried ${it.hurried}" }\n\n    /** Volumes of the players in use')
ed(E,'fileHead(url, info.headers)?.let','(if (platform.Foundation.NSProcessInfo.processInfo.environment["NOLIST"] != null) null else fileHead(url, info.headers))?.let')
def off(name, old, new=None): ed(E, old, new or 'if ("%s" !in probeOff) { %s }' % (name, old))
off('HURRY','song.hurried = true; player.playImmediatelyAtRate(settings.speed.coerceIn(0.5f, 2f))','song.hurried = true; if ("HURRY" !in probeOff) player.playImmediatelyAtRate(settings.speed.coerceIn(0.5f, 2f))')
off('BUFFER','item.preferredForwardBufferDuration = if (early) EARLY_SECONDS else AHEAD_SECONDS','if ("BUFFER" !in probeOff) { item.preferredForwardBufferDuration = if (early) EARLY_SECONDS else AHEAD_SECONDS }')
off('PITCH','item.audioTimePitchAlgorithm = AVAudioTimePitchAlgorithmTimeDomain')
off('TRIM','if (durationMs < told) item','if ("TRIM" !in probeOff && durationMs < told) item')
off('NOWPLAYING','nowPlaying.update(new, settings.speed)')
L='mobile/shared/src/iosMain/kotlin/tide/player/SongPlaylist.kt'
ed(L,'setDelegate(this, dispatch_get_main_queue())','setDelegate(this, if ("QUEUE" in probeOff) platform.darwin.dispatch_queue_create("tide.playlist", null) else dispatch_get_main_queue())')
ed(L,'/** Never in the form','internal val probeOff: String by lazy { platform.Foundation.NSProcessInfo.processInfo.environment["OFF"] as? String ?: "" }\n\n/** Never in the form')
s=io.open(T,encoding='utf-8').read()
i=s.index('fun a_download_read_twice_still_ends_on_time'); j=s.index('val from = nowMs()',i); a='until("end") { heard.isNotEmpty() }'; k=s.index(a,j)
s=s[:k]+'until("end") { tell(offline); heard.isNotEmpty() }'+s[k+len(a):]
a='until("crossfade to finish") {\n'; assert s.count(a)==1
s=s.replace(a,a+'            tell(engine)\n')
a='    private fun until('; assert s.count(a)==1
s=s.replace(a,'    private var toldAt = 0L\n    private fun tell(engine: IosAudioEngine) { if (nowMs() - toldAt >= 200) { toldAt = nowMs(); println("PROBE ${toldAt % 100_000} ${engine.probe()}") } }\n\n'+a)
io.open(T,'w',encoding='utf-8').write(s)
