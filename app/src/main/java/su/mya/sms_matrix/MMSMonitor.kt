package su.mya.sms_matrix

import android.content.ContentResolver
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Monitors the system MMS database for newly received multimedia messages.
 */
class MMSMonitor(
	private val context: Context
) {
	private val contentResolver: ContentResolver = context.contentResolver
	private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
	private var mmsObserver: ContentObserver? = null
	private val prefs = context.getSharedPreferences("mms_monitor", Context.MODE_PRIVATE)
	private val processLock = Any()
	private val retryScheduled = AtomicBoolean(false)
	private var lastProcessedId = -1L
	private val loggedIds = HashSet<Long>()
	private val firstSeenMs = HashMap<Long, Long>()

	companion object {
		private const val TAG = "MMSMonitor"
		private val MMS_URI: Uri = Uri.parse("content://mms")
		private val MMS_INBOX_URI: Uri = Uri.parse("content://mms/inbox")
		private val MMS_PART_URI: Uri = Uri.parse("content://mms/part")
		private const val KEY_LAST_ID = "last_processed_id"
		private const val MMS_TYPE_RETRIEVE_CONF = 132
		private const val GIVE_UP_AFTER_SEC = 600L
		private const val SETTLE_MS = 3_000L
	}

	/**
	 * Registers the content observer and captures initial message count snapshot.
	 */
	fun startMMSMonitoring() {
		try {
			lastProcessedId = prefs.getLong(KEY_LAST_ID, -1L)
			if (lastProcessedId < 0) {
				lastProcessedId = currentMaxInboxId()
				prefs.edit().putLong(KEY_LAST_ID, lastProcessedId).apply()
			}
			Log.d(TAG, "Last processed MMS id = $lastProcessedId")

			val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
				override fun onChange(selfChange: Boolean) {
					super.onChange(selfChange)
					scope.launch {
						processMmsChange()
					}
				}
			}
			mmsObserver = observer
			contentResolver.registerContentObserver(MMS_URI, true, observer)
			scope.launch { processMmsChange() }
		} catch (e: Exception) {
			Log.e(TAG, "Failed to start MMS monitoring", e)
		}
	}

	/**
	 * Unregisters the content observer and releases background coroutine scope.
	 */
	fun stopMMSMonitoring() {
		try {
			mmsObserver?.let { contentResolver.unregisterContentObserver(it) }
			mmsObserver = null
			scope.cancel()
		} catch (e: Exception) {
			Log.e(TAG, "Failed to stop MMS monitoring", e)
		}
	}

	private fun currentMaxInboxId(): Long {
		return try {
			contentResolver.query(
				MMS_INBOX_URI, arrayOf(Telephony.Mms._ID), null, null, "${Telephony.Mms._ID} DESC LIMIT 1"
			)?.use { c -> if (c.moveToFirst()) c.getLong(0) else 0L } ?: 0L
		} catch (e: Exception) {
			Log.e(TAG, "Failed to read newest MMS id", e)
			0L
		}
	}

	/**
	 * Handles every inbox MMS newer than the last one handled, oldest first. A message whose
	 * download or parts are not ready yet is retried shortly, and abandoned after ten minutes.
	 */
	private fun processMmsChange() {
		synchronized(processLock) {
			try {
				var waiting = false
				val nowMs = System.currentTimeMillis()
				contentResolver.query(
					MMS_INBOX_URI,
					arrayOf(Telephony.Mms._ID, Telephony.Mms.MESSAGE_TYPE, Telephony.Mms.DATE),
					"${Telephony.Mms._ID} > ?",
					arrayOf(lastProcessedId.toString()),
					"${Telephony.Mms._ID} ASC"
				)?.use { cursor ->
					while (cursor.moveToNext()) {
						val id = cursor.getLong(0)
						val type = cursor.getInt(1)
						val waitedSec = (nowMs - firstSeenMs.getOrPut(id) { nowMs }) / 1000
						if (loggedIds.add(id)) {
							AppLogger.log("New MMS #$id noticed (type=$type)", LogLevel.INFO)
						}
						val seenForMs = nowMs - (firstSeenMs[id] ?: nowMs)
						if (type == MMS_TYPE_RETRIEVE_CONF && seenForMs < SETTLE_MS) {
							waiting = true
							break
						}
						val handled = type == MMS_TYPE_RETRIEVE_CONF && extractAndSendMms(id.toInt())
						if (handled) {
							AppLogger.log("MMS #$id passed to Matrix", LogLevel.SUCCESS)
						} else if (waitedSec <= GIVE_UP_AFTER_SEC) {
							waiting = true
							break
						} else {
							AppLogger.log("MMS #$id skipped after 10 minutes (type=$type, nothing to forward)", LogLevel.WARNING)
						}
						firstSeenMs.remove(id)
						lastProcessedId = id
						prefs.edit().putLong(KEY_LAST_ID, id).apply()
					}
				}
				if (waiting) scheduleRetry()
			} catch (e: Exception) {
				Log.e(TAG, "Error processing MMS change", e)
			}
		}
	}

	private fun scheduleRetry() {
		if (!retryScheduled.compareAndSet(false, true)) return
		scope.launch {
			delay(3_000)
			retryScheduled.set(false)
			processMmsChange()
		}
	}

	private class MediaItem(val bytes: ByteArray, val name: String, val mime: String, val type: String)

	/**
	 * Sends the text and every attachment of one MMS to Matrix, each with its own message type.
	 * Returns true if anything was handed over.
	 */
	private fun extractAndSendMms(mmsId: Int): Boolean {
		var textMessage = ""
		val media = mutableListOf<MediaItem>()

		val partSelection = "${Telephony.Mms.Part.MSG_ID} = ?"
		val partArgs = arrayOf(mmsId.toString())

		contentResolver.query(MMS_PART_URI, null, partSelection, partArgs, null)?.use { partCursor ->
			val ctIndex = partCursor.getColumnIndex(Telephony.Mms.Part.CONTENT_TYPE)
			val idIndex = partCursor.getColumnIndex(Telephony.Mms.Part._ID)
			val nameIndex = partCursor.getColumnIndex(Telephony.Mms.Part.NAME)
			val textIndex = partCursor.getColumnIndex(Telephony.Mms.Part.TEXT)

			while (partCursor.moveToNext()) {
				val contentType = if (ctIndex >= 0) partCursor.getString(ctIndex) ?: "" else ""
				val partId = if (idIndex >= 0) partCursor.getString(idIndex) ?: "" else ""
				val partName = if (nameIndex >= 0) partCursor.getString(nameIndex) ?: "" else ""

				if (contentType.equals("text/plain", ignoreCase = true)) {
					val rawData = readPartBytes(partId)
					val partText = if (rawData.isNotEmpty()) {
						String(rawData)
					} else if (textIndex >= 0) {
						partCursor.getString(textIndex) ?: ""
					} else {
						""
					}
					if (partText.isNotBlank()) {
						textMessage = if (textMessage.isEmpty()) partText else textMessage + "\n" + partText
					}
				} else if (isImageType(contentType) || isVideoType(contentType)) {
					val bytes = readPartBytes(partId)
					if (bytes.isNotEmpty()) {
						media.add(
							MediaItem(
								bytes = bytes,
								name = if (partName.isNotEmpty()) partName else "mms_attachment_${partId}",
								mime = contentType,
								type = if (isImageType(contentType)) {
									MatrixHelper.MESSAGE_TYPE_IMAGE
								} else {
									MatrixHelper.MESSAGE_TYPE_VIDEO
								}
							)
						)
					}
				}
			}
		}

		val addressUri = Uri.parse("content://mms/$mmsId/addr")
		val addrSelection = "${Telephony.Mms.Addr.TYPE} = 137" // PduHeaders.FROM
		var senderAddress = ""

		contentResolver.query(addressUri, null, addrSelection, null, null)?.use { addrCursor ->
			val addressIndex = addrCursor.getColumnIndex(Telephony.Mms.Addr.ADDRESS)
			if (addrCursor.moveToFirst() && addressIndex >= 0) {
				senderAddress = addrCursor.getString(addressIndex) ?: ""
			}
		}

		if (senderAddress.isBlank()) {
			return false
		}

		// A group text lists more than two people (sender, you and at least one more).
		// Replies from Element can only go to the sender, so every group message is labelled.
		val people = HashSet<String>()
		contentResolver.query(addressUri, null, null, null, null)?.use { c ->
			val idx = c.getColumnIndex(Telephony.Mms.Addr.ADDRESS)
			while (idx >= 0 && c.moveToNext()) {
				val addr = c.getString(idx) ?: continue
				if (addr.isBlank() || addr.contains("insert-address-token")) continue
				val digits = addr.filter { it.isDigit() }
				people.add(if (digits.length >= 7) digits.takeLast(10) else addr)
			}
		}
		if (people.size >= 3) {
			textMessage = "\uD83D\uDC65 Group text (a reply from Element goes only to this person)" +
				if (textMessage.isNotBlank()) ": $textMessage" else ""
			AppLogger.log("MMS #$mmsId is a group text (${people.size} people)", LogLevel.INFO)
		}

		for (item in media) {
			AppLogger.log("Handing photo to service (${item.bytes.size / 1024} KB, ${item.mime})", LogLevel.INFO)
			try {
				Utilities.sendMatrix(context, item.bytes, senderAddress, item.type, item.name, item.mime)
			} catch (t: Throwable) {
				AppLogger.log("Could not hand photo to service: ${t.javaClass.simpleName} ${t.message}", LogLevel.ERROR)
			}
		}
		if (textMessage.isNotBlank()) {
			Utilities.sendMatrix(context, textMessage, senderAddress, MatrixHelper.MESSAGE_TYPE_TEXT)
		}
		AppLogger.log(
			"MMS #$mmsId: ${media.size} attachment(s)" + if (textMessage.isNotBlank()) " and text" else "",
			LogLevel.INFO
		)
		return media.isNotEmpty() || textMessage.isNotBlank()
	}

	private fun readPartBytes(partId: String): ByteArray {
		val partUri = Uri.parse("content://mms/part/$partId")
		return try {
			contentResolver.openInputStream(partUri)?.use { input ->
				val buffer = ByteArrayOutputStream()
				val temp = ByteArray(1024)
				var read: Int
				while (input.read(temp).also { read = it } != -1) {
					buffer.write(temp, 0, read)
				}
				buffer.toByteArray()
			} ?: ByteArray(0)
		} catch (e: Exception) {
			Log.e(TAG, "Failed to read part data for partId=$partId", e)
			ByteArray(0)
		}
	}

	private fun isImageType(mime: String): Boolean {
		return mime.startsWith("image/", ignoreCase = true)
	}

	private fun isVideoType(mime: String): Boolean {
		return mime.startsWith("video/", ignoreCase = true)
	}
}
