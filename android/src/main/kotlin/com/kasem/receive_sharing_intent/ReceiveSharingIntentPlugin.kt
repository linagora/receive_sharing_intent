package com.kasem.receive_sharing_intent

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
import android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import android.os.Build
import android.util.Log
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.MethodChannel.MethodCallHandler
import io.flutter.plugin.common.MethodChannel.Result
import io.flutter.plugin.common.PluginRegistry.NewIntentListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URLConnection
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

private const val MESSAGES_CHANNEL = "receive_sharing_intent/messages"
private const val EVENTS_CHANNEL_MEDIA = "receive_sharing_intent/events-media"
private const val EVENTS_CHANNEL_TEXT = "receive_sharing_intent/events-text"

private val SHARE_ACTIONS = setOf(
        Intent.ACTION_VIEW, Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE, Intent.ACTION_SENDTO)

// Copies and thumbnails run on `executor` (one thread, so shares keep their order); every field
// below is touched on the main thread only, the results come back through `main`.
class ReceiveSharingIntentPlugin internal constructor(private val executor: ExecutorService) :
        FlutterPlugin, ActivityAware, MethodCallHandler, EventChannel.StreamHandler, NewIntentListener {

    constructor() : this(Executors.newSingleThreadExecutor())

    private val main = Handler(Looper.getMainLooper())

    private var initialMedia: JSONArray? = null
    private var latestMedia: JSONArray? = null

    // Copies of initial intents still running, the getInitialMedia calls held until they are done,
    // and a stamp that `reset` moves so that a copy it cancelled is ignored when it ends.
    private var pendingInitial = 0
    private val waitingInitial = mutableListOf<Result>()
    private var initialStamp = 0
    private var released = false

    private class Shared(val media: JSONArray?)

    private var eventSinkMedia: EventChannel.EventSink? = null

    private var binding: ActivityPluginBinding? = null
    internal lateinit var applicationContext: Context

    private fun setupCallbackChannels(binaryMessenger: BinaryMessenger) {
        val mChannel = MethodChannel(binaryMessenger, MESSAGES_CHANNEL)
        mChannel.setMethodCallHandler(this)

        val eChannelMedia = EventChannel(binaryMessenger, EVENTS_CHANNEL_MEDIA)
        eChannelMedia.setStreamHandler(this)

        val eChannelText = EventChannel(binaryMessenger, EVENTS_CHANNEL_TEXT)
        eChannelText.setStreamHandler(this)
    }

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        applicationContext = binding.applicationContext
        setupCallbackChannels(binding.binaryMessenger)
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        released = true
        waitingInitial.clear() // the engine is gone, nobody reads an answer
        executor.shutdownNow()
    }

    override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
        eventSinkMedia = events
    }

    override fun onCancel(arguments: Any?) {
        eventSinkMedia = null
    }

    override fun onMethodCall(call: MethodCall, result: Result) {
        when (call.method) {
            "getInitialMedia" ->
                if (pendingInitial > 0) waitingInitial.add(result) else result.success(initialMedia?.toString())
            "reset" -> {
                initialStamp++
                pendingInitial = 0
                initialMedia = null
                latestMedia = null
                answerWaitingInitial()
                result.success(null)
            }

            else -> result.notImplemented()
        }
    }

    private fun handleIntent(intent: Intent, initial: Boolean) {
        // A plain launch has nothing to copy: getInitialMedia must not wait for it.
        if (released || intent.action !in SHARE_ACTIONS) return
        // Recents starts the app again with the old share: it was already handled.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val shared = Intent(intent) // the thread of the copy never reads the activity's own intent
        val stamp = initialStamp
        if (initial) pendingInitial++
        executor.execute {
            val outcome = try {
                readShare(shared)
            } catch (e: Exception) {
                Log.w("ReceiveSharingIntent", "Cannot read share: ${e.javaClass.simpleName}")
                null
            }
            main.post { deliver(outcome, initial, stamp) }
        }
    }

    private fun deliver(shared: Shared?, initial: Boolean, stamp: Int) {
        if (released) return
        // The initial intent is read with getInitialMedia, never sent on the stream.
        if (initial && stamp != initialStamp) return // reset cancelled this copy
        if (shared != null) {
            if (initial) initialMedia = shared.media
            latestMedia = shared.media
            if (!initial) eventSinkMedia?.success(latestMedia?.toString())
        }
        if (initial && --pendingInitial == 0) answerWaitingInitial()
    }

    private fun answerWaitingInitial() {
        val results = waitingInitial.toList()
        waitingInitial.clear()
        results.forEach { it.success(initialMedia?.toString()) }
    }

    // Runs on the executor; null when the intent is no share.
    private fun readShare(intent: Intent): Shared? = when {
        // Sharing or opening media (image, video, text, file)
        intent.type != null && (
                intent.action == Intent.ACTION_VIEW
                        || intent.action == Intent.ACTION_SEND
                        || intent.action == Intent.ACTION_SEND_MULTIPLE) -> Shared(getMediaUris(intent))

        // Opening URL
        intent.action == Intent.ACTION_VIEW -> Shared(JSONArray(
                listOf(JSONObject()
                        .put("path", intent.dataString)
                        .put("type", MediaType.URL.value))
        ))

        // Opening email contact
        intent.scheme?.startsWith("mailto") == true &&
                intent.action == Intent.ACTION_SENDTO -> Shared(JSONArray(
                listOf(JSONObject()
                        .put("path", intent.data?.schemeSpecificPart)
                        .put("type", MediaType.MAILTO.value))
        ))

        else -> null
    }

    private fun getMediaUris(intent: Intent?): JSONArray? {
        if (intent == null) return null
        // The chat picked in the share sheet (direct share) travels with every item of its share.
        val conversationId = intent.getStringExtra(Intent.EXTRA_SHORTCUT_ID)

        return when (intent.action) {
            Intent.ACTION_VIEW -> {
                val uri = intent.data
                JSONArray(toJsonObjects(uri, null, intent.type))
            }

            Intent.ACTION_SEND -> {
                val uri = intent.parcelable<Uri>(Intent.EXTRA_STREAM)
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                JSONArray(toJsonObjects(uri, text, intent.type).onEach { it.put("conversationId", conversationId) })
            }

            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = intent.parcelableArrayList<Uri>(Intent.EXTRA_STREAM)
                val mimeTypes = intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)
                val taken = mutableSetOf<File>()

                uris?.flatMapIndexed { index, uri ->
                    toJsonObjects(uri, null, mimeTypes?.getOrNull(index), taken)
                }?.onEach { it.put("conversationId", conversationId) }?.let { JSONArray(it) }
            }

            else -> null
        }
    }

    // content can only be uri or string; an unreadable uri is reported, never dropped silently
    private fun toJsonObjects(uri: Uri?, text: String?, mimeType: String?,
                              taken: MutableSet<File> = mutableSetOf()): List<JSONObject> {
        val fileObject = uri?.let {
            FileDirectory.getReadablePath(applicationContext, it, taken)?.let { path -> fileJsonObject(path, mimeType) }
                    ?: unreadableJsonObject(it, mimeType)
        }
        // Next to a file the mime type is the file's, so the text, such as a caption, gets its own.
        val textObject = text?.let { textJsonObject(it, if (uri != null) "text/plain" else mimeType) }
        return listOfNotNull(fileObject, textObject)
    }

    private fun fileJsonObject(path: String, mimeType: String?): JSONObject {
        val mType = mimeType ?: URLConnection.guessContentTypeFromName(path)
        // A copy is always a file, so "text" only ever means the characters in "path".
        val type = MediaType.fromMimeType(mType).let { if (it == MediaType.TEXT) MediaType.FILE else it }
        val (thumbnail, duration) = getThumbnailAndDuration(path, type)
        return JSONObject()
                .put("path", path)
                .put("type", type.value)
                .put("mimeType", mType)
                .put("thumbnail", thumbnail)
                .put("duration", duration)
    }

    private fun textJsonObject(text: String, mimeType: String?): JSONObject = JSONObject()
            .put("path", text)
            // Shared text is literal whatever the sender's mime type says, so it never names a file.
            .put("type", MediaType.TEXT.value)
            .put("mimeType", mimeType)

    private fun unreadableJsonObject(uri: Uri, mimeType: String?): JSONObject = JSONObject()
            .put("path", uri.toString())
            .put("type", MediaType.UNREADABLE.value)
            .put("mimeType", mimeType)

    // Get video thumbnail and duration; a video that cannot be decoded is shared without them.
    private fun getThumbnailAndDuration(path: String, type: MediaType): Pair<String?, Long?> {
        if (type != MediaType.VIDEO) return Pair(null, null) // get thumbnail and duration for video only
        val retriever = MediaMetadataRetriever()
        return try {
            extractVideoThumbnail(retriever, path)
        } catch (e: Exception) {
            Log.w("ReceiveSharingIntent", "Cannot read video metadata: ${e.javaClass.simpleName}")
            Pair(null, null)
        } finally {
            retriever.release()
        }
    }

    private fun extractVideoThumbnail(retriever: MediaMetadataRetriever, path: String): Pair<String?, Long?> {
        retriever.setDataSource(path)
        val duration = retriever.extractMetadata(METADATA_KEY_DURATION)?.toLongOrNull()
        val bitmap = retriever.getScaledFrameAtTime(-1, OPTION_CLOSEST_SYNC, 360, 360)
        if (bitmap == null) return Pair(null, null)
        // A name nobody has yet, in the folder of the copies: it never replaces a shared file.
        val targetFile = File.createTempFile("thumbnail_", ".png", FileDirectory.sharedFilesDir(applicationContext))
        FileOutputStream(targetFile).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bitmap.recycle()
        return Pair(targetFile.path, duration)
    }

    enum class MediaType(val value: String) {
        IMAGE("image"), VIDEO("video"), TEXT("text"), FILE("file"), URL("url"), MAILTO("mailto"),
        UNREADABLE("unreadable");

        companion object {
            fun fromMimeType(mimeType: String?): MediaType {
                return when {
                    mimeType?.startsWith("image") == true -> IMAGE
                    mimeType?.startsWith("video") == true -> VIDEO
                    mimeType?.startsWith("text") == true -> TEXT
                    else -> FILE
                }
            }
        }
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        this.binding = binding
        binding.addOnNewIntentListener(this)
        handleIntent(binding.activity.intent, true)
    }

    override fun onDetachedFromActivityForConfigChanges() {
        binding?.removeOnNewIntentListener(this)
    }

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) {
        this.binding = binding
        binding.addOnNewIntentListener(this)
    }

    override fun onDetachedFromActivity() {
        binding?.removeOnNewIntentListener(this)
    }

    override fun onNewIntent(intent: Intent): Boolean {
        handleIntent(intent, false)
        return false
    }

    inline fun <reified T : Parcelable> Intent.parcelable(key: String): T? = when {
        Build.VERSION.SDK_INT >= 33 -> getParcelableExtra(key, T::class.java)
        else -> @Suppress("DEPRECATION") getParcelableExtra(key) as? T
    }

    inline fun <reified T : Parcelable> Intent.parcelableArrayList(key: String): ArrayList<T>? = when {
        Build.VERSION.SDK_INT >= 33 -> getParcelableArrayListExtra(key, T::class.java)
        else -> @Suppress("DEPRECATION") getParcelableArrayListExtra(key)
    }
}
