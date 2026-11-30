package com.paos.transport.binder

import org.junit.Assert.assertEquals
import org.junit.Test

class BinderConstantsTest {
    @Test
    fun canonicalCallerIdMasksFullCertHash() {
        val id = VerifiedPackageIdentity(
            packageName = "com.paos.phoneagent",
            uid = 10200,
            certSha256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        )
        assertEquals(
            "android:pkg=com.paos.phoneagent;uid=10200;cert=0123456789abcdef",
            id.canonicalCallerId
        )
    }
}
