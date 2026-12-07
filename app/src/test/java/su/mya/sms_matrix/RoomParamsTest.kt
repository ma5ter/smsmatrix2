package su.mya.sms_matrix

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class RoomParamsTest {
	@Test
	fun skipsEncryptionWhenDisabled() {
		// Arrange
		val encrypt = false

		// Act
		val params = buildCreateRoomParams("Alice", "+15550100", "@user:example.org", encrypt)

		// Assert
		assertNull(params.algorithm)
	}

	@Test
	fun enablesEncryptionWhenEnabled() {
		// Arrange
		val encrypt = true

		// Act
		val params = buildCreateRoomParams("Alice", "+15550100", "@user:example.org", encrypt)

		// Assert
		assertNotNull(params.algorithm)
	}
}
