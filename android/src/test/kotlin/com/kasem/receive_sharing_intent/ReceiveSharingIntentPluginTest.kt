package com.kasem.receive_sharing_intent

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
import android.net.Uri
import android.os.Looper
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import org.robolectric.shadows.util.DataSource
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.lang.reflect.Proxy
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class ReceiveSharingIntentPluginTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private val readable = Uri.parse("content://$AUTHORITY/shared/1")
    private val unreadable = Uri.parse("content://$AUTHORITY/missing/1")
    private val cachedVideo = File(context.cacheDir, "shared_files/clip.mp4")
    private val events = mutableListOf<JSONArray>()

    // What the user sees, in order: the answers to getInitialMedia and the events of the stream.
    private val log = mutableListOf<String>()
    private val executor = QueueExecutor()
    private val plugin = ReceiveSharingIntentPlugin(executor)

    @Before
    fun setUp() {
        FileDirectoryContentUriTest.FakeProvider.displayName = "photo.jpg"
        FileDirectoryContentUriTest.FakeProvider.queryError = null
        Robolectric.setupContentProvider(FileDirectoryContentUriTest.FakeProvider::class.java, AUTHORITY)
        shadowOf(context.contentResolver).registerInputStream(readable, ByteArrayInputStream("content".toByteArray()))

        plugin.applicationContext = context
        listen(plugin)
    }

    private fun listen(target: ReceiveSharingIntentPlugin) {
        target.onListen(null, object : EventChannel.EventSink {
            override fun success(event: Any?) {
                events.add(JSONArray(event as String))
                log.add("event")
            }

            override fun error(code: String, message: String?, details: Any?) = Unit
            override fun endOfStream() = Unit
        })
    }

    @Test
    fun send_unreadableUriWithoutText_reportsOneUnreadable() {
        share(Intent(Intent.ACTION_SEND).setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, unreadable))

        val entries = events.single()
        assertEquals(1, entries.length())
        assertEquals("unreadable", entries.getJSONObject(0).getString("type"))
        assertEquals(unreadable.toString(), entries.getJSONObject(0).getString("path"))
    }

    @Test
    fun send_readableTextFormatUri_reportsCopyAsFileKeepingMimeType() {
        FileDirectoryContentUriTest.FakeProvider.displayName = "contact.vcf"
        share(Intent(Intent.ACTION_SEND).setType("text/x-vcard").putExtra(Intent.EXTRA_STREAM, readable))

        val entry = events.single().getJSONObject(0)
        assertEquals("file", entry.getString("type"))
        assertEquals("text/x-vcard", entry.getString("mimeType"))
        assertEquals(File(context.cacheDir, "shared_files/contact.vcf").path, entry.getString("path"))
    }

    @Test
    fun send_unreadableUriWithText_reportsUnreadableThenText() {
        share(Intent(Intent.ACTION_SEND).setType("image/jpeg")
                .putExtra(Intent.EXTRA_STREAM, unreadable)
                .putExtra(Intent.EXTRA_TEXT, "hi"))

        val entries = events.single()
        assertEquals(2, entries.length())
        assertEquals("unreadable", entries.getJSONObject(0).getString("type"))
        assertEquals("hi", entries.getJSONObject(1).getString("path"))
        assertEquals("text", entries.getJSONObject(1).getString("type"))
        assertEquals("text/plain", entries.getJSONObject(1).getString("mimeType"))
    }

    @Test
    fun sendMultiple_readableAndUnreadable_reportsFileThenUnreadable() {
        shareImages(readable, unreadable)

        val entries = events.single()
        assertEquals(2, entries.length())
        assertEquals("image", entries.getJSONObject(0).getString("type"))
        assertEquals("photo.jpg", entries.getJSONObject(0).getString("path").substringAfterLast('/'))
        assertEquals("unreadable", entries.getJSONObject(1).getString("type"))
    }

    @Test
    fun sendMultiple_allUnreadable_reportsEachUnreadable() {
        shareImages(unreadable, unreadable)

        val entries = events.single()
        assertEquals(2, entries.length())
        assertEquals("unreadable", entries.getJSONObject(0).getString("type"))
        assertEquals("unreadable", entries.getJSONObject(1).getString("type"))
    }

    @Test
    fun view_unreadableUri_reportsOneUnreadable() {
        share(Intent(Intent.ACTION_VIEW).setDataAndType(unreadable, "image/jpeg"))

        val entries = events.single()
        assertEquals(1, entries.length())
        assertEquals("unreadable", entries.getJSONObject(0).getString("type"))
    }

    @Test
    fun send_textOnly_keepsSharedMimeType() {
        share(Intent(Intent.ACTION_SEND).setType("text/html").putExtra(Intent.EXTRA_TEXT, "<b>hi</b>"))

        val entries = events.single()
        assertEquals(1, entries.length())
        assertEquals("<b>hi</b>", entries.getJSONObject(0).getString("path"))
        assertEquals("text", entries.getJSONObject(0).getString("type"))
        assertEquals("text/html", entries.getJSONObject(0).getString("mimeType"))
    }

    @Test
    fun send_textOnlyWithFileMimeType_reportsText() {
        val path = File(context.cacheDir, "shared_files/report.pdf").path
        share(Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_TEXT, path))

        val entry = events.single().getJSONObject(0)
        assertEquals(path, entry.getString("path"))
        assertEquals("text", entry.getString("type"))
        assertEquals("application/pdf", entry.getString("mimeType"))
    }

    @Test
    @Config(sdk = [34]) // getScaledFrameAtTime needs API 27, the default test SDK is minSdk 19
    fun send_video_reportsThumbnailAndDuration() {
        val video = DataSource.toDataSource(cachedVideo.path)
        ShadowMediaMetadataRetriever.addMetadata(video, METADATA_KEY_DURATION, "1500")
        ShadowMediaMetadataRetriever.addScaledFrame(video, -1, 360, 360,
                Bitmap.createBitmap(360, 360, Bitmap.Config.ARGB_8888))

        shareVideo()

        val entries = events.single()
        assertEquals(1, entries.length())
        assertEquals("video", entries.getJSONObject(0).getString("type"))
        assertEquals(1500L, entries.getJSONObject(0).getLong("duration"))
        assertTrue(File(entries.getJSONObject(0).getString("thumbnail")).exists())
    }

    @Test
    fun send_undecodableVideo_reportsVideoWithoutThumbnail() {
        ShadowMediaMetadataRetriever.addException(DataSource.toDataSource(cachedVideo.path),
                RuntimeException("setDataSource failed"))

        shareVideo()

        val entries = events.single()
        assertEquals(1, entries.length())
        assertEquals("video", entries.getJSONObject(0).getString("type"))
        assertEquals(cachedVideo.path, entries.getJSONObject(0).getString("path"))
        assertFalse(entries.getJSONObject(0).has("thumbnail"))
        assertFalse(entries.getJSONObject(0).has("duration"))
    }

    @Test
    fun sendMultiple_twoUrisWithSameDisplayName_keepsBothContents() {
        val second = Uri.parse("content://$AUTHORITY/shared/2")
        shadowOf(context.contentResolver).registerInputStream(second, ByteArrayInputStream("second".toByteArray()))

        shareImages(readable, second)

        val entries = events.single()
        val firstPath = entries.getJSONObject(0).getString("path")
        val secondPath = entries.getJSONObject(1).getString("path")
        assertTrue("both items point at one copy", firstPath != secondPath)
        assertEquals("content", File(firstPath).readText())
        assertEquals("second", File(secondPath).readText())
    }

    @Test
    fun sendMultiple_sameDisplayNameAsEarlierShare_overwritesKeepingName() {
        shareImages(readable)
        val second = Uri.parse("content://$AUTHORITY/shared/2")
        shadowOf(context.contentResolver).registerInputStream(second, ByteArrayInputStream("second".toByteArray()))

        shareImages(second)

        val earlierPath = events[0].getJSONObject(0).getString("path")
        val laterPath = events[1].getJSONObject(0).getString("path")
        assertEquals(earlierPath, laterPath)
        assertEquals("second", File(laterPath).readText())
    }

    @Test
    fun send_readableUriWithText_reportsFileThenText() {
        share(Intent(Intent.ACTION_SEND).setType("image/jpeg")
                .putExtra(Intent.EXTRA_STREAM, readable)
                .putExtra(Intent.EXTRA_TEXT, "caption"))

        val entries = events.single()
        assertEquals(2, entries.length())
        assertEquals("image", entries.getJSONObject(0).getString("type"))
        assertEquals("caption", entries.getJSONObject(1).getString("path"))
        assertEquals("text", entries.getJSONObject(1).getString("type"))
    }

    // ---- the initial share: copied off the main thread, read with getInitialMedia ----

    @Test
    fun getInitialMedia_duringTheInitialCopy_waitsForItThenAnswersEveryCallOnce() {
        attachWith(sendImage())
        val first = getInitialMedia()
        val second = getInitialMedia()

        executor.runAll()
        idleMain()

        assertEquals(1, first.answers.size)
        assertEquals(1, second.answers.size)
        val entry = JSONArray(first.answers.single() as String).getJSONObject(0)
        assertEquals("image", entry.getString("type"))
        assertEquals("photo.jpg", entry.getString("path").substringAfterLast('/'))
        assertEquals(first.answers, second.answers)

        settle() // nothing else is going to answer them again
        reset()
        assertEquals(1, first.answers.size)
        assertEquals(1, second.answers.size)
    }

    @Test
    fun getInitialMedia_beforeTheInitialCopyEnds_isNotAnswered() {
        attachWith(sendImage())

        val held = getInitialMedia()
        executor.runAll() // copied, but its result is still on the way to the main thread

        assertTrue(held.answers.isEmpty())
        idleMain()
        assertEquals(1, held.answers.size)
    }

    @Test
    fun getInitialMedia_afterTheInitialCopy_answersAtOnceWithTheSameMedia() {
        attachWith(sendImage())
        settle()

        val late = getInitialMedia()

        assertEquals(1, late.answers.size)
        assertEquals("photo.jpg", JSONArray(late.answers.single() as String)
                .getJSONObject(0).getString("path").substringAfterLast('/'))
    }

    @Test
    fun getInitialMedia_withoutAnActivity_answersNullAtOnce() {
        val answer = getInitialMedia()

        assertEquals(listOf<Any?>(null), answer.answers)
    }

    @Test
    fun getInitialMedia_whenTheAppWasOpenedWithoutAShare_answersNullAtOnce() {
        attachWith(Intent(Intent.ACTION_MAIN))

        val answer = getInitialMedia()

        assertEquals("answered before any copy could end", listOf<Any?>(null), answer.answers)
    }

    @Test
    fun getInitialMedia_whenTheOpeningIntentIsNoShare_answersNullOnceSettled() {
        attachWith(Intent(Intent.ACTION_MAIN))
        val answer = getInitialMedia()

        settle()

        assertEquals(listOf<Any?>(null), answer.answers)
        assertTrue(events.isEmpty())
    }

    @Test
    fun reset_duringTheInitialCopy_answersTheHeldCallsWithNullAndDropsTheCopy() {
        attachWith(sendImage())
        val held = getInitialMedia()

        reset()

        assertEquals("the held call is answered at once", listOf<Any?>(null), held.answers)

        settle() // the cancelled copy ends now

        assertEquals("answered exactly once", listOf<Any?>(null), held.answers)
        assertEquals(listOf<Any?>(null), getInitialMedia().answers)
        assertTrue("the cancelled media is not sent on the stream", events.isEmpty())
    }

    @Test
    fun reset_afterTheInitialShareWasRead_forgetsIt() {
        attachWith(sendImage())
        settle()

        reset()

        assertEquals(listOf<Any?>(null), getInitialMedia().answers)
    }

    @Test
    fun reset_duringTheInitialCopy_doesNotCancelTheCopyOfALaterInitialIntent() {
        attachWith(sendImage())
        reset()

        attachWith(sendText("second"))
        val held = getInitialMedia()
        settle()

        assertEquals("second", JSONArray(held.answers.single() as String).getJSONObject(0).getString("path"))
    }

    // ---- the app reopened from Android's Recents: the old share is not a new one ----

    @Test
    fun getInitialMedia_whenReopenedFromRecentsWithTheOldSend_answersNullAtOnceAndCopiesNothing() {
        attachWith(sendImage().addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))

        val answer = getInitialMedia()
        assertEquals("answered before any copy could end", listOf<Any?>(null), answer.answers)
        settle()

        assertEquals(listOf<Any?>(null), answer.answers)
        assertSharedFilesEmpty()
        assertTrue(events.isEmpty())
    }

    @Test
    fun getInitialMedia_whenReopenedFromRecentsWithTheOldSendMultiple_answersNullAtOnceAndCopiesNothing() {
        attachWith(Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/*")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(readable))
                .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/jpeg"))
                .addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))

        val answer = getInitialMedia()
        assertEquals("answered before any copy could end", listOf<Any?>(null), answer.answers)
        settle()

        assertEquals(listOf<Any?>(null), answer.answers)
        assertSharedFilesEmpty()
        assertTrue(events.isEmpty())
    }

    private fun assertSharedFilesEmpty() {
        val copies = File(context.cacheDir, "shared_files").listFiles()?.map { it.name }.orEmpty()
        assertTrue("copied again: $copies", copies.isEmpty())
    }

    // ---- shares that arrive while another is copied ----

    @Test
    fun aShareDuringTheInitialCopy_isSentOnTheStreamAfterTheInitialShareIsAnswered() {
        attachWith(sendText("initial"))
        val held = getInitialMedia()

        plugin.onNewIntent(sendText("next"))
        assertTrue("nothing is delivered before a copy ends", events.isEmpty())
        settle()

        assertEquals(listOf("initial", "event"), log)
        assertEquals("initial", JSONArray(held.answers.single() as String).getJSONObject(0).getString("path"))
        assertEquals("next", events.single().getJSONObject(0).getString("path"))
    }

    @Test
    fun sharesDuringACopy_areSentInTheOrderTheyArrived() {
        attachWith(sendText("initial"))

        plugin.onNewIntent(sendText("one"))
        plugin.onNewIntent(sendText("two"))
        plugin.onNewIntent(sendText("three"))
        settle()

        assertEquals(listOf("one", "two", "three"),
                events.map { it.getJSONObject(0).getString("path") })
    }

    @Test
    fun aShareDuringTheInitialCopy_isStillSentWhenTheAppResetsMeanwhile() {
        attachWith(sendText("initial"))
        val held = getInitialMedia()
        plugin.onNewIntent(sendText("next"))

        reset()
        settle()

        assertEquals(listOf<Any?>(null), held.answers)
        assertEquals("next", events.single().getJSONObject(0).getString("path"))
        assertEquals(1, events.size)
    }

    @Test
    fun theInitialShare_isNeverSentOnTheStream() {
        attachWith(sendImage())
        val held = getInitialMedia()

        settle()

        assertEquals(1, held.answers.size)
        assertTrue(events.isEmpty())
    }

    // ---- the chat picked in the share sheet travels with its share ----

    @Test
    fun send_withShortcutId_everyItemOfTheShareCarriesIt() {
        share(sendImage().putExtra(Intent.EXTRA_TEXT, "caption").putExtra(Intent.EXTRA_SHORTCUT_ID, "!a:srv"))
        share(Intent(Intent.ACTION_SEND).setType("image/jpeg")
                .putExtra(Intent.EXTRA_STREAM, unreadable).putExtra(Intent.EXTRA_SHORTCUT_ID, "!b:srv"))

        assertEquals(listOf("image", "text"), events[0].types())
        assertEquals(listOf("!a:srv", "!a:srv"), events[0].conversationIds())
        assertEquals(listOf("unreadable"), events[1].types())
        assertEquals(listOf("!b:srv"), events[1].conversationIds())
    }

    @Test
    fun sendMultiple_withShortcutId_fileAndUnreadableCarryIt() {
        share(Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/*")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(readable, unreadable))
                .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/jpeg", "image/jpeg"))
                .putExtra(Intent.EXTRA_SHORTCUT_ID, "!a:srv"))

        assertEquals(listOf("image", "unreadable"), events.single().types())
        assertEquals(listOf("!a:srv", "!a:srv"), events.single().conversationIds())
    }

    @Test
    fun withoutAChatPicked_conversationIdIsAbsentOrNull() {
        share(sendImage())
        share(Intent(Intent.ACTION_SEND).setType("image/jpeg")
                .putExtra(Intent.EXTRA_STREAM, unreadable).putExtra(Intent.EXTRA_SHORTCUT_ID, null as String?))
        // The shortcut id is only a share target: a view or a mailto never carries a chat.
        share(Intent(Intent.ACTION_VIEW).setDataAndType(unreadable, "image/jpeg")
                .putExtra(Intent.EXTRA_SHORTCUT_ID, "!a:srv"))
        share(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:a@b.c")).putExtra(Intent.EXTRA_SHORTCUT_ID, "!a:srv"))

        assertEquals(4, events.size)
        events.forEach { assertEquals(listOf<String?>(null), it.conversationIds()) }
    }

    @Test
    fun twoSharesWithCopiesEndingInReverse_eachEventKeepsItsOwnChat() {
        plugin.onNewIntent(sendText("share A").putExtra(Intent.EXTRA_SHORTCUT_ID, "!a:srv"))
        plugin.onNewIntent(sendText("share B").putExtra(Intent.EXTRA_SHORTCUT_ID, "!b:srv"))

        executor.runAllNewestFirst()
        idleMain()

        assertEquals(mapOf("share A" to "!a:srv", "share B" to "!b:srv"), events.chatByPath())
    }

    @Test
    fun aLiveShareDuringTheInitialShare_bothKeepTheirOwnChatWhicheverCopyEndsFirst() {
        attachWith(sendText("initial").putExtra(Intent.EXTRA_SHORTCUT_ID, "!a:srv"))
        val held = getInitialMedia()
        plugin.onNewIntent(sendText("live").putExtra(Intent.EXTRA_SHORTCUT_ID, "!b:srv"))

        executor.runAllNewestFirst()
        idleMain()

        val initial = JSONArray(held.answers.single() as String)
        assertEquals("initial", initial.getJSONObject(0).getString("path"))
        assertEquals(listOf("!a:srv"), initial.conversationIds())
        assertEquals(mapOf("live" to "!b:srv"), events.chatByPath())
    }

    private fun JSONArray.types() = (0 until length()).map { getJSONObject(it).getString("type") }

    private fun JSONArray.conversationIds() = (0 until length()).map {
        getJSONObject(it).let { item -> if (item.isNull("conversationId")) null else item.getString("conversationId") }
    }

    private fun List<JSONArray>.chatByPath() = flatMap { entries ->
        (0 until entries.length()).map { entries.getJSONObject(it) }
    }.associate { it.getString("path") to it.optString("conversationId", "") }

    // ---- where the copy runs ----

    @Test
    fun theCopy_doesNotRunOnTheMainThread() {
        val reads = mutableListOf<Thread>()
        val stream = object : InputStream() {
            private val bytes = "content".toByteArray().inputStream()
            override fun read(): Int = bytes.read().also { reads.add(Thread.currentThread()) }
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                    bytes.read(b, off, len).also { reads.add(Thread.currentThread()) }
        }
        shadowOf(context.contentResolver).registerInputStream(readable, stream)
        val threaded = Executors.newSingleThreadExecutor()
        val onThread = ReceiveSharingIntentPlugin(threaded)
        onThread.applicationContext = context
        listen(onThread)

        onThread.onNewIntent(sendImage())
        assertTrue("onNewIntent returns before the copy ends", events.isEmpty())
        threaded.shutdown()
        assertTrue(threaded.awaitTermination(10, TimeUnit.SECONDS))
        idleMain()

        assertEquals(1, events.size)
        assertTrue("the content was read", reads.isNotEmpty())
        assertTrue(reads.none { it === Looper.getMainLooper().thread })
        assertEquals("content", File(events.single().getJSONObject(0).getString("path")).readText())
    }

    // ---- the thumbnail of a video ----

    @Test
    @Config(sdk = [34])
    fun videoThumbnail_isInTheSharedFilesFolder() {
        videoWithFrame()

        shareVideo()

        val thumbnail = File(events.single().getJSONObject(0).getString("thumbnail"))
        assertEquals(File(context.cacheDir, "shared_files").canonicalPath, thumbnail.parentFile!!.canonicalPath)
        assertTrue(thumbnail.length() > 0)
    }

    @Test
    @Config(sdk = [34])
    fun videoThumbnail_neverOverwritesASharedFile() {
        videoWithFrame()
        // Names a thumbnail used to take: the one of the video, in the cache folder of the copies.
        val shared = File(context.cacheDir, "shared_files/clip.mp4.png").apply {
            parentFile!!.mkdirs()
            writeText("an image the user shared")
        }

        shareVideo()

        val thumbnail = File(events.single().getJSONObject(0).getString("thumbnail"))
        assertNotEquals(shared.canonicalPath, thumbnail.canonicalPath)
        assertEquals("an image the user shared", shared.readText())
        assertTrue(File(events.single().getJSONObject(0).getString("path")).exists())
    }

    @Test
    @Config(sdk = [34])
    fun videoThumbnail_ofTwoSharesOfOneVideo_areTwoFiles() {
        videoWithFrame()

        shareVideo()
        shareVideo()

        val first = events[0].getJSONObject(0).getString("thumbnail")
        val second = events[1].getJSONObject(0).getString("thumbnail")
        assertNotEquals(first, second)
        assertTrue(File(first).exists())
        assertTrue(File(second).exists())
    }

    private fun videoWithFrame() {
        val video = DataSource.toDataSource(cachedVideo.path)
        ShadowMediaMetadataRetriever.addMetadata(video, METADATA_KEY_DURATION, "1500")
        ShadowMediaMetadataRetriever.addScaledFrame(video, -1, 360, 360,
                Bitmap.createBitmap(360, 360, Bitmap.Config.ARGB_8888))
    }

    private fun sendImage() = Intent(Intent.ACTION_SEND).setType("image/jpeg")
            .putExtra(Intent.EXTRA_STREAM, readable)

    private fun sendText(text: String) = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, text)

    // The activity the plugin is attached to opened with [intent].
    private fun attachWith(intent: Intent) {
        val activity = Robolectric.buildActivity(Activity::class.java, intent).get()
        val binding = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ActivityPluginBinding::class.java)) { _, method, _ ->
            if (method.name == "getActivity") activity else null
        } as ActivityPluginBinding
        plugin.onAttachedToActivity(binding)
    }

    private fun getInitialMedia(): Answers = Answers(log).also {
        plugin.onMethodCall(MethodCall("getInitialMedia", null), it)
    }

    private fun reset() {
        val answer = Answers(log)
        plugin.onMethodCall(MethodCall("reset", null), answer)
        assertEquals(listOf<Any?>(null), answer.answers)
    }

    // The copy runs on the executor and its result comes back on the main thread: wait for both.
    private fun settle() {
        executor.runAll()
        idleMain()
    }

    private fun idleMain() = shadowOf(Looper.getMainLooper()).idle()

    private fun share(intent: Intent) {
        plugin.onNewIntent(intent)
        settle()
    }

    private fun shareImages(vararg uris: Uri) {
        share(Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/*")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(*uris))
                .putExtra(Intent.EXTRA_MIME_TYPES, Array(uris.size) { "image/jpeg" }))
    }

    private fun shareVideo() {
        FileDirectoryContentUriTest.FakeProvider.displayName = "clip.mp4"
        share(Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, readable))
    }

    private companion object {
        const val AUTHORITY = "com.kasem.receive_sharing_intent.test"
    }
}

/** An executor that keeps what it is given until the test lets it run, on the calling thread. */
private class QueueExecutor : AbstractExecutorService() {
    private val queue = ArrayDeque<Runnable>()
    private var stopped = false

    override fun execute(command: Runnable) {
        queue.addLast(command)
    }

    fun runAll() {
        while (queue.isNotEmpty()) queue.removeFirst().run()
    }

    // The copies end in the opposite order to the one they were started in.
    fun runAllNewestFirst() {
        while (queue.isNotEmpty()) queue.removeLast().run()
    }

    override fun shutdown() {
        stopped = true
    }

    override fun shutdownNow(): MutableList<Runnable> {
        stopped = true
        return queue.toMutableList().also { queue.clear() }
    }

    override fun isShutdown() = stopped
    override fun isTerminated() = stopped && queue.isEmpty()
    override fun awaitTermination(timeout: Long, unit: TimeUnit) = isTerminated
}

/** What the Dart side receives for one call of the method channel. */
private class Answers(private val log: MutableList<String>) : MethodChannel.Result {
    val answers = mutableListOf<Any?>()

    override fun success(result: Any?) {
        answers.add(result)
        log.add("initial")
    }

    override fun error(errorCode: String, errorMessage: String?, errorDetails: Any?) {
        answers.add("error:$errorCode")
    }

    override fun notImplemented() {
        answers.add("notImplemented")
    }
}
