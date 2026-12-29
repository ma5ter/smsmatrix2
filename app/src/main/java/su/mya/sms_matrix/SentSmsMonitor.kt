package su.mya.sms_matrix

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Watches the system SMS database for texts sent from the phone (for example typed in the
 * Messages app) and reports each one once through [onSent].
 */
class SentSmsMonitor(
	context: Context,
	private val onSent: (address: String, body: String) -> Unit
) {
	private val contentResolver = context.contentResolver
	private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
	private val mutex = Mutex()
	private val processedIds = LinkedHashSet<Long>()
	private var observer: ContentObserver? = null
	private var startedAt = 0L

	companion object {
		private const val TAG = "SentSmsMonitor"
		private const val MAX_TRACKED_IDS = 1000
	}

	fun start() {
		if (observer != null) return
		startedAt = System.currentTimeMillis()
		val obs = object : ContentObserver(Handler(Looper.getMainLooper())) {
			override fun onChange(selfChange: Boolean) {
				super.onChange(selfChange)
				scope.launch { processNewSent() }
			}
		}
		try {
			contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, obs)
			observer = obs
		} catch (e: Exception) {
			Log.e(TAG, "Failed to start sent SMS monitoring", e)
		}
	}

	fun stop() {
		try {
			observer?.let { contentResolver.unregisterContentObserver(it) }
			observer = null
			scope.cancel()
		} catch (e: Exception) {
			Log.e(TAG, "Failed to stop sent SMS monitoring", e)
		}
	}

	private suspend fun processNewSent() = mutex.withLock {
		val projection = arrayOf(Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY)
		val selection = "${Telephony.Sms.DATE} >= ?"
		val args = arrayOf(startedAt.toString())
		try {
			contentResolver.query(
				Telephony.Sms.Sent.CONTENT_URI, projection, selection, args,
				"${Telephony.Sms.DATE} ASC"
			)?.use { cursor ->
				val idCol = cursor.getColumnIndexOrThrow(Telephony.Sms._ID)
				val addressCol = cursor.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
				val bodyCol = cursor.getColumnIndexOrThrow(Telephony.Sms.BODY)
				while (cursor.moveToNext()) {
					val id = cursor.getLong(idCol)
					if (!processedIds.add(id)) continue
					val address = cursor.getString(addressCol) ?: continue
					val body = cursor.getString(bodyCol) ?: continue
					onSent(address, body)
				}
			}
		} catch (e: Exception) {
			Log.e(TAG, "Failed to process sent SMS", e)
		}
		while (processedIds.size > MAX_TRACKED_IDS) {
			processedIds.remove(processedIds.first())
		}
	}
}
