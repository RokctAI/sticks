package com.app.demo

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.RequiresApi
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit

/**
 * Records a meeting on the phone, word for word (Ray, 2026-12-25: "So you can
 * send a stupid person to briefing and he comes with word for word").
 *
 * The app listens itself, so one sound goes to two places at the same time:
 * the sound file, and the phone's own speech to text, which Android 13 and
 * newer lets an app feed. Two apps can't hear the microphone at once, so on an
 * older phone the old way stays (words only, meeting_recorder.dart).
 *
 * Everything is written while people speak: when the phone dies, what was
 * said until then is in the folder. Nothing here sends anything anywhere.
 */
object MeetingSound {
    const val RATE = 16_000
    /** 100 milliseconds of sound: 16 bits, one channel. */
    const val PIECE = RATE / 10 * 2
}

/** The sound of one meeting as an .aac file that can be played however it ends: every piece stands by itself. */
class MeetingSoundFile(file: File) : Closeable {
    private val out = FileOutputStream(file, true)
    private val info = MediaCodec.BufferInfo()
    private var samples = 0L
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
        val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, MeetingSound.RATE, 1)
        f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        f.setInteger(MediaFormat.KEY_BIT_RATE, 32_000) // about 14 MB an hour
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        start()
    }

    fun write(pcm: ByteArray, size: Int = pcm.size) {
        var at = 0
        while (at < size) {
            val i = codec.dequeueInputBuffer(10_000)
            if (i >= 0) {
                val b = codec.getInputBuffer(i)!!
                b.clear()
                val n = minOf(b.remaining(), size - at)
                b.put(pcm, at, n)
                codec.queueInputBuffer(i, 0, n, samples * 1_000_000 / MeetingSound.RATE, 0)
                samples += n / 2
                at += n
            }
            drain(0)
        }
    }

    private fun drain(wait: Long): Boolean {
        while (true) {
            val i = codec.dequeueOutputBuffer(info, wait)
            if (i == MediaCodec.INFO_TRY_AGAIN_LATER) return false
            if (i < 0) continue
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                val frame = ByteArray(info.size + 7)
                head(frame)
                codec.getOutputBuffer(i)!!.apply { position(info.offset) }.get(frame, 7, info.size)
                out.write(frame)
            }
            codec.releaseOutputBuffer(i, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
        }
    }

    /** The seven bytes (ADTS) that let a player start at any frame: AAC-LC, 16 kHz, one channel. */
    private fun head(f: ByteArray) {
        val n = f.size
        f[0] = 0xFF.toByte()
        f[1] = 0xF1.toByte()
        f[2] = ((1 shl 6) or (8 shl 2)).toByte()
        f[3] = ((1 shl 6) or (n shr 11)).toByte()
        f[4] = (n shr 3).toByte()
        f[5] = (((n and 7) shl 5) or 0x1F).toByte()
        f[6] = 0xFC.toByte()
    }

    override fun close() {
        try {
            val end = SystemClock.elapsedRealtime() + 2_000
            while (SystemClock.elapsedRealtime() < end) {
                val i = codec.dequeueInputBuffer(10_000)
                drain(0)
                if (i < 0) continue
                codec.queueInputBuffer(i, 0, 0, samples * 1_000_000 / MeetingSound.RATE, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                while (SystemClock.elapsedRealtime() < end && !drain(10_000)) { /* the last frames */ }
                break
            }
        } finally {
            codec.release()
            out.close()
        }
    }
}

/**
 * The phone's own speech to text, given our sound. One session runs for as
 * long as the phone lets it; when it ends by itself the next one goes on with
 * the sound that waited, so nothing said in between is missed.
 */
@RequiresApi(33)
class MeetingWords(
    private val context: Context,
    private val language: String,
    /** A finished stretch of speech, for good. */
    private val said: (String) -> Unit,
    /** The words of the stretch that is still being said. */
    private val saying: (String) -> Unit,
    /** Why the words stopped for good; the sound goes on. */
    private val stopped: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val waiting = LinkedBlockingDeque<ByteArray>()
    /** What this session was given since its last words: the next session gets it again when this one breaks off. */
    private val given = ArrayDeque<ByteArray>()
    private var ears: SpeechRecognizer? = null
    private var pipe: ParcelFileDescriptor? = null
    private var feeder: Thread? = null
    @Volatile private var session = 0
    private var failures = 0
    private var partial = ""
    /** What on this phone can turn our sound into words, best first; the next one's turn comes when one never does. */
    private var choices: List<Way> = emptyList()
    private var choice = 0
    private var gotWords = false
    @Volatile private var lastTaken = SystemClock.elapsedRealtime()
    @Volatile private var ending = false
    @Volatile private var over = false
    private var whenDone: (() -> Unit)? = null

    /** Whether the words are made on the phone itself, so without internet. */
    val withoutInternet get() = choices.getOrNull(choice)?.offline == true && gotWords

    fun give(pcm: ByteArray) {
        if (over) return
        waiting.add(pcm)
        // Five minutes behind: the phone isn't taking our sound at all.
        while (waiting.size > 3_000) waiting.poll()
        if (waiting.size > 80 && SystemClock.elapsedRealtime() - lastTaken > 8_000) {
            lastTaken = SystemClock.elapsedRealtime()
            main.post { next("not_taking_sound") }
        }
    }

    /**
     * Words made on the phone itself come first: they need no internet, and the sound goes to nobody. Else a speech
     * service of the phone does it, first without internet and then with it.
     */
    fun start() = main.post {
        val google = ComponentName("com.google.android.googlequicksearchbox", "com.google.android.voicesearch.serviceapi.GoogleRecognitionService")
        val here = context.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
            .map { ComponentName(it.serviceInfo.packageName, it.serviceInfo.name) }
        val services = here.filter { it == google } + null + here.filter { it != google }
        val rest = services.map { Way("", it, language, true) } + services.map { Way("", it, language, false) }
        onPhone(context, language, get = true) { tag, _ -> begin(if (tag == null) rest else listOf(Way(ON_PHONE, null, tag, true)) + rest) }
    }

    private fun begin(list: List<Way>) {
        choices = list
        lastTaken = SystemClock.elapsedRealtime()
        listen()
    }

    /** This one can't do it: the next one starts with the sound that waited. */
    private fun next(why: String) {
        if (over) return
        note("${choices.getOrNull(choice)}: $why")
        failures = 0
        gotWords = false
        if (++choice >= choices.size) giveUp(why) else again(0, lost = true)
    }

    /** Lets the last words come, then calls [done]. */
    fun finish(done: () -> Unit) = main.post {
        whenDone = done
        if (over) return@post finished()
        ending = true
        waiting.add(ByteArray(0))
        // The words left are made faster than they were said; a phone that is stuck doesn't hold the meeting up.
        main.postDelayed({ finished() }, 8_000L + waiting.size * 50L)
    }

    private fun intent(own: ParcelFileDescriptor, way: Way) = ask(way.language).apply {
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        if (way.offline) putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY)
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, own)
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, MeetingSound.RATE)
        putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
    }

    private fun listen() {
        if (over) return
        closeSession()
        val mine = ++session
        val way = choices[choice]
        val r = when {
            way.where == ON_PHONE -> SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            way.service != null -> SpeechRecognizer.createSpeechRecognizer(context, way.service)
            else -> SpeechRecognizer.createSpeechRecognizer(context)
        }
        ears = r
        r.setRecognitionListener(Hears(mine))
        val (theirs, ours) = ParcelFileDescriptor.createPipe()
        pipe = ours
        r.startListening(intent(theirs, way))
        main.postDelayed({ theirs.close() }, 5_000) // their copy is their own by now
        feeder = Thread({ feed(ours, mine) }, "meeting-words").apply { start() }
    }

    private fun feed(to: ParcelFileDescriptor, mine: Int) {
        try {
            FileOutputStream(to.fileDescriptor).use { out ->
                while (!Thread.interrupted()) {
                    val piece = waiting.poll(200, TimeUnit.MILLISECONDS) ?: continue
                    if (piece.isEmpty()) return // the meeting is over: closing the pipe says so
                    try {
                        out.write(piece)
                        synchronized(given) {
                            if (mine == session) given.addLast(piece)
                            while (given.size > 3_000) given.removeFirst()
                        }
                        lastTaken = SystemClock.elapsedRealtime()
                    } catch (e: Exception) {
                        waiting.addFirst(piece) // the next session starts with it
                        throw e
                    }
                }
            }
        } catch (_: Exception) {
            // The phone closed its side: the listener hears that too.
        } finally {
            try { to.close() } catch (_: Exception) {}
        }
    }

    private fun closeSession() {
        feeder?.interrupt()
        feeder = null
        try { pipe?.close() } catch (_: Exception) {}
        pipe = null
        ears?.destroy()
        ears = null
    }

    /** [lost]: this session broke off, so what it was given and never wrote down is given again. */
    private fun again(after: Long, lost: Boolean = false) {
        if (partial.isNotBlank()) forget()
        keepPartial()
        val old = feeder
        closeSession() // at once, or it would go on swallowing sound until the next one listens
        old?.join(200)
        synchronized(given) {
            session++
            if (lost) while (given.isNotEmpty()) waiting.addFirst(given.removeLast())
            given.clear()
        }
        if (ending && waiting.none { it.isNotEmpty() }) return finished()
        main.postDelayed({ listen() }, after)
    }

    /** What was given so far has been written down. */
    private fun forget() = synchronized(given) { given.clear() }

    /** A session that broke off had words on the way: they are kept as they were. */
    private fun keepPartial() {
        val p = partial.trim()
        partial = ""
        if (p.isNotEmpty()) said(p)
    }

    private fun giveUp(why: String) {
        if (over) return
        keepPartial()
        over = true
        closeSession()
        waiting.clear()
        stopped(why)
        if (whenDone != null) finished()
    }

    private fun finished() {
        val done = whenDone ?: return
        whenDone = null
        keepPartial()
        over = true
        closeSession()
        done()
    }

    private fun best(b: Bundle?) = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()

    /** One way for this phone to turn sound into words. */
    private data class Way(val where: String, val service: ComponentName?, val language: String, val offline: Boolean) {
        override fun toString() = "${service?.packageName ?: where.ifEmpty { "the phone's own" }} $language${if (offline) " offline" else ""}"
    }

    companion object {
        private const val ON_PHONE = "on the phone"

        /** This way doesn't have the language: asking again changes nothing. */
        private val NEVER = setOf(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)

        private fun ask(language: String) = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
        }

        /** [language] as [list] has it: itself, else the same language of another country. */
        internal fun fit(list: List<String>, language: String) =
            list.firstOrNull { it.equals(language, true) }
                // English of here is nearer to Britain's than to America's.
                ?: list.firstOrNull { language.startsWith("en", true) && it.equals("en-GB", true) }
                ?: list.firstOrNull { it.substringBefore('-').equals(language.substringBefore('-'), true) }

        /**
         * The language this phone writes down by itself, without internet, that fits [language]; null when it has
         * none. The second answer is true when the phone can still get it; with [get] it is asked to, once.
         */
        fun onPhone(context: Context, language: String, get: Boolean, answer: (String?, Boolean) -> Unit) {
            if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) return answer(null, false)
            val asked = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            var answered = false
            fun say(tag: String?, can: Boolean) {
                if (answered) return
                answered = true
                // Gone at once, the phone would drop the language it was asked to get.
                Handler(Looper.getMainLooper()).postDelayed({ asked.destroy() }, if (can) 20_000 else 0)
                answer(tag, can)
            }
            Handler(Looper.getMainLooper()).postDelayed({ say(null, false) }, 3_000)
            asked.checkRecognitionSupport(ask(language), context.mainExecutor, object : RecognitionSupportCallback {
                override fun onSupportResult(s: RecognitionSupport) {
                    note("on the phone: ${s.installedOnDeviceLanguages}, can get: ${s.supportedOnDeviceLanguages}")
                    fit(s.installedOnDeviceLanguages, language)?.let { return say(it, false) }
                    val can = fit(s.supportedOnDeviceLanguages, language)
                    if (can != null && get && !answered) asked.triggerModelDownload(ask(can))
                    say(null, can != null)
                }

                override fun onError(error: Int) = say(null, false)
            })
        }

        /** What the phone's speech to text does, never what was said; the tests read along. */
        var note: (String) -> Unit = { android.util.Log.i("SticksMeeting", it) }
    }

    private inner class Hears(private val mine: Int) : RecognitionListener {
        private val stale get() = mine != session || over

        private fun keep(b: Bundle?) {
            val words = best(b)
            partial = ""
            if (words.isEmpty()) return
            failures = 0
            gotWords = true
            forget()
            said(words)
        }

        override fun onPartialResults(b: Bundle?) {
            if (stale) return
            val w = best(b)
            if (w.isEmpty()) return
            partial = w
            saying(w)
        }

        override fun onSegmentResults(b: Bundle) {
            if (!stale) keep(b)
        }

        override fun onEndOfSegmentedSession() {
            if (!stale) again(0)
        }

        override fun onResults(b: Bundle?) {
            if (stale) return
            keep(b)
            again(0)
        }

        override fun onError(error: Int) {
            if (stale) return
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> again(0) // a quiet stretch
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> giveUp("no_permission")
                else -> {
                    failures++
                    // One that gave words before gets more tries: the internet comes and goes.
                    val more = if (gotWords) 60 else if (error in NEVER) 0 else 2
                    if (failures > more) next("error_$error") else again(minOf(500L * failures, 5_000L), lost = true)
                }
            }
        }

        override fun onReadyForSpeech(b: Bundle?) = note("ready: ${choices[choice]}")
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(v: Float) {}
        override fun onBufferReceived(b: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(type: Int, b: Bundle?) {}
    }
}

/** One meeting being recorded into [folder]: sound.aac and words.txt, both written as it goes. */
class SticksMeetingRecorder(
    private val context: Context,
    private val folder: File,
    private val language: String,
    /** Everything said so far, and what is being said now. */
    private val heard: (words: String, now: String) -> Unit = { _, _ -> },
    private val trouble: (why: String) -> Unit = {},
) {
    private val wordsFile = File(folder, "words.txt")
    private val text = StringBuilder()
    private var file: MeetingSoundFile? = null
    private var words: MeetingWords? = null
    private var mic: AudioRecord? = null
    private var micThread: Thread? = null
    @Volatile private var on = false
    @Volatile private var bytes = 0L

    val seconds get() = (bytes / 2 / MeetingSound.RATE).toInt()
    val said get() = synchronized(text) { text.toString() }
    val withoutInternet get() = Build.VERSION.SDK_INT >= 33 && words?.withoutInternet == true

    /** Ready for [push], with no microphone: a meeting whose sound comes from the app's own page. */
    fun open() {
        folder.mkdirs()
        if (wordsFile.exists()) text.append(wordsFile.readText())
        file = MeetingSoundFile(File(folder, "sound.aac"))
        on = true
        if (Build.VERSION.SDK_INT >= 33) {
            words = MeetingWords(context, language, ::keep, { heard(said, it) }, trouble).also { it.start() }
        } else {
            trouble("old_android")
        }
    }

    /** False when the phone won't let the app listen. */
    @SuppressLint("MissingPermission")
    fun openMicrophone(): Boolean {
        val least = AudioRecord.getMinBufferSize(MeetingSound.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val r = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, MeetingSound.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(least, MeetingSound.PIECE * 20))
        } catch (_: Exception) {
            return false
        }
        if (r.state != AudioRecord.STATE_INITIALIZED) return false.also { r.release() }
        r.startRecording()
        if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) return false.also { r.release() }
        open()
        mic = r
        micThread = Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            while (on) {
                val piece = ByteArray(MeetingSound.PIECE)
                val n = r.read(piece, 0, piece.size)
                if (n > 0) push(if (n == piece.size) piece else piece.copyOf(n))
                if (n < 0) {
                    trouble("microphone_$n")
                    break
                }
            }
        }, "meeting-sound").apply { start() }
        return true
    }

    @Synchronized
    fun push(pcm: ByteArray) {
        if (!on || pcm.isEmpty()) return
        file?.write(pcm)
        bytes += pcm.size
        if (Build.VERSION.SDK_INT >= 33) words?.give(pcm)
    }

    private fun keep(w: String) {
        synchronized(text) {
            val piece = (if (text.isEmpty() || text.endsWith("\n")) "" else " ") + w
            text.append(piece)
            FileOutputStream(wordsFile, true).use {
                it.write(piece.toByteArray())
                it.fd.sync()
            }
        }
        heard(said, "")
    }

    /** Stops listening at once; [done] comes when the last words are written. */
    fun stop(done: () -> Unit) {
        synchronized(this) { on = false }
        micThread?.join(1_000)
        mic?.let {
            try { it.stop() } catch (_: Exception) {}
            it.release()
        }
        mic = null
        synchronized(this) {
            try { file?.close() } catch (_: Exception) {}
            file = null
        }
        val w = words
        if (Build.VERSION.SDK_INT >= 33 && w != null) w.finish(done) else Handler(Looper.getMainLooper()).post(done)
    }
}
