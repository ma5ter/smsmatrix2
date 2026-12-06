package su.mya.sms_matrix

import org.matrix.android.sdk.api.session.room.model.create.CreateRoomParams

/**
 * Builds params for a bridged DM room. `encrypt` = false skips megolm, for homeservers run without E2EE.
 */
fun buildCreateRoomParams(name: String, topic: String, invitee: String, encrypt: Boolean): CreateRoomParams {
	return CreateRoomParams().apply {
		this.name = name
		this.topic = topic
		invitedUserIds.add(invitee)
		isDirect = true
		if (encrypt) enableEncryption()
	}
}
